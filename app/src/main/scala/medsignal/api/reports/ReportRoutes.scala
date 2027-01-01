package medsignal.api.reports

import java.time.{Clock, Instant, LocalDate, YearMonth, ZoneId}
import java.time.format.DateTimeFormatter
import java.util.Locale

import scala.util.Try

import cats.effect.IO
import cats.syntax.all.*
import doobie.{ConnectionIO, Transactor}
import doobie.implicits.*
import medsignal.api.{Database, Respond, RouteGroup}
import medsignal.api.auth.Identity
import medsignal.api.purchases.{SiteImpact, SiteRecall}
import org.http4s.{Headers, HttpRoutes, MediaType, Request, Response, Status}
import org.http4s.dsl.io.*
import org.http4s.headers.{`Content-Disposition`, `Content-Type`}
import org.typelevel.ci.CIString
import org.slf4j.LoggerFactory

/** How documents are headed and in which zone their times are written. */
final case class ReportSettings(siteName: String, zone: ZoneId)

object ReportSettings:

  /** `MEDSIGNAL_SITE_NAME` and `MEDSIGNAL_TIME_ZONE` (such as `America/Chicago`; UTC when not set). */
  def load(env: Map[String, String] = sys.env): ReportSettings =
    def value(name: String) = env.get(name).map(_.trim).filter(_.nonEmpty)
    ReportSettings(
      value("MEDSIGNAL_SITE_NAME").getOrElse("This site"),
      value("MEDSIGNAL_TIME_ZONE").flatMap(z => Try(ZoneId.of(z)).toOption).getOrElse(ZoneId.of("UTC"))
    )

/** The recall record for a surveyor, the monthly packet and the activity export. Reads only.
  *
  * `GET /api/reports/recall/{number}[?format=csv]`, `GET /api/reports/packet?month=yyyy-MM`, `GET
  * /api/reports/activity?from=&to=&format=csv`.
  */
object ReportRoutes extends RouteGroup:

  private val log = LoggerFactory.getLogger(getClass)

  val ensureTables: ConnectionIO[Unit] = doobie.FC.unit

  private object Format extends OptionalQueryParamDecoderMatcher[String]("format")
  private object MonthQ extends OptionalQueryParamDecoderMatcher[String]("month")
  private object From extends OptionalQueryParamDecoderMatcher[String]("from")
  private object To extends OptionalQueryParamDecoderMatcher[String]("to")

  private def stamp(request: Request[IO], settings: ReportSettings, now: Instant): Stamp =
    Stamp(
      settings.siteName,
      settings.zone.getId,
      Words.time(now, settings.zone),
      Identity.of(request).map(_.name)
    )

  private def csv(fileName: String, body: String): Response[IO] =
    Response[IO](Status.Ok)
      .withEntity(body)
      .withContentType(`Content-Type`(MediaType.text.csv, org.http4s.Charset.`UTF-8`))
      .putHeaders(`Content-Disposition`("attachment", Map(CIString("filename") -> fileName)))

  private def guarded(response: IO[Response[IO]]): IO[Response[IO]] =
    response.handleErrorWith { e =>
      IO(log.error("report failed", e)) *> Respond.error(Status.InternalServerError, "internal error")
    }

  private def record(
      xa: Transactor[IO],
      request: Request[IO],
      number: String,
      format: Option[String],
      settings: ReportSettings,
      now: Instant,
      impact: ConnectionIO[List[SiteRecall]]
  ): IO[Response[IO]] =
    val read = (Store.log, Store.recall(number), Database.tablesExist("recall_notice")).tupled
    read.transact(xa).flatMap { case ((all, checksKept), notice, published) =>
      val own = all.of(number)
      val known = notice.isDefined || own != Log()
      if !known && !published then Respond.error(Status.ServiceUnavailable, Respond.NotPublished)
      else if !known then Respond.error(Status.NotFound, s"no recall $number")
      else if format.contains("csv") then
        val missing = Records.missing(CaseState(own)).map(number -> _)
        val safeName = number.filter(c => c.isLetterOrDigit || c == '-')
        IO.pure(csv(s"recall-$safeName.csv", CsvOut.timeline(Timeline.of(own), settings.zone, missing)))
      else
        // a failed match must not hide the record; the page says it could not be matched
        impact.transact(xa).attempt.flatMap { matched =>
          matched.left.foreach(e => log.error("site impact failed", e))
          val finding = matched.toOption.flatMap(_.find(_.recallNumber == number))
          val built = Records.build(
            stamp(request, settings, now),
            notice.getOrElse(RecallInfo(number)),
            notice.isDefined,
            own,
            finding,
            checksKept,
            now,
            settings.zone
          )
          val shown =
            if matched.isRight then built
            else built.copy(purchasesNote = "Not recorded: the purchases could not be matched just now.")
          Respond.json(Status.Ok, shown)
        }
    }

  private val MonthName = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)

  private def packet(
      request: Request[IO],
      period: Period,
      settings: ReportSettings,
      now: Instant,
      matched: Option[List[SiteRecall]]
  ): ConnectionIO[Packet] =
    val zone = settings.zone
    val from = period.month.atDay(1)
    val until = period.month.plusMonths(1).atDay(1)
    for
      all <- Store.log.map(_._1)
      info <- Store.recalls(all.recallNumbers)
      loaded <- Store.purchasesLoaded
      shortages <- (Store.shortages, Store.formulary).mapN(Packets.shortages)
      labels <- Store.labels(from, until)
      signals <- Store.signals(from, until)
    yield
      val handling = Packets.recalls(all, info, period, zone, matched, loaded)
      val through =
        if period.partial then s"$from to now (${Words.time(period.cutoff, zone)}); the month is not over"
        else s"$from to ${until.minusDays(1)}"
      Packet(
        stamp(request, settings, now),
        period.month.toString,
        MonthName.format(period.month),
        through,
        period.partial,
        handling.summary,
        handling.figures,
        handling.recalls,
        handling.overdue,
        handling.gap,
        handling.grouped,
        shortages,
        labels,
        signals
      )

  private def activity(
      xa: Transactor[IO],
      from: LocalDate,
      to: LocalDate,
      settings: ReportSettings
  ): IO[Response[IO]] =
    val start = from.atStartOfDay(settings.zone).toInstant
    val end = to.plusDays(1).atStartOfDay(settings.zone).toInstant
    Store.log.transact(xa).map { (all, _) =>
      val grouped = all.groups.flatMap(g =>
        Timeline.ofGroup(g, all.alertSteps, s"grouped alert of ${g.recallNumbers.size} older recalls")
      )
      val entries =
        (Timeline.of(all) ++ grouped).filter(e => !e.at.isBefore(start) && e.at.isBefore(end)).sortBy(_.at)
      csv(s"recall-activity-$from-to-$to.csv", CsvOut.timeline(entries, settings.zone))
    }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] =
    routes(xa, Clock.systemUTC(), ReportSettings.load())

  def routes(
      xa: Transactor[IO],
      clock: Clock,
      settings: ReportSettings,
      impact: ConnectionIO[List[SiteRecall]] = SiteImpact.open
  ): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case request @ GET -> Root / "api" / "reports" / "recall" / number :? Format(format) =>
      guarded(IO(clock.instant()).flatMap(record(xa, request, number, format, settings, _, impact)))

    case request @ GET -> Root / "api" / "reports" / "packet" :? MonthQ(text) =>
      guarded(IO(clock.instant()).flatMap { now =>
        val month = text match
          case None    => Some(YearMonth.from(now.atZone(settings.zone)))
          case Some(t) => Try(YearMonth.parse(t)).toOption
        month match
          case None        => Respond.error(Status.BadRequest, "month must be yyyy-MM")
          case Some(asked) =>
            Period.of(asked, settings.zone, now) match
              case None         => Respond.error(Status.BadRequest, s"the month $asked has not started")
              case Some(period) =>
                // matched on its own: a failed match must not hide the packet, and is said on it
                impact
                  .transact(xa)
                  .attempt
                  .flatMap { matched =>
                    matched.left.foreach(e => log.error("site impact failed", e))
                    packet(request, period, settings, now, matched.toOption)
                      .transact(xa)
                      .flatMap(Respond.json(Status.Ok, _))
                  }
      })

    case GET -> Root / "api" / "reports" / "activity" :? From(from) +& To(to) +& Format(format) =>
      def day(text: Option[String]) = text.flatMap(t => Try(LocalDate.parse(t)).toOption)
      (day(from), day(to)) match
        case _ if format.exists(_ != "csv")      => Respond.error(Status.BadRequest, "format must be csv")
        case (Some(a), Some(b)) if !a.isAfter(b) => guarded(activity(xa, a, b, settings))
        case (Some(_), Some(_))                  =>
          Respond.error(Status.BadRequest, "from must not be after to")
        case _ => Respond.error(Status.BadRequest, "from and to must be dates yyyy-MM-dd")
  }
