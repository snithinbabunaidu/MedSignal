package medsignal.api.feed

import java.sql.{Date, Timestamp}
import java.time.{Clock, LocalDate, LocalDateTime, ZoneOffset}
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicBoolean

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.Codec
import medsignal.api.{Database, Respond, RouteGroup}
import medsignal.api.jobs.{Job, Jobs}
import medsignal.api.site.WatchRoutes
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** How current the recall list is. Times are UTC. */
final case class FeedState(
    recalls: Long,
    open: Long,
    latestReportDate: Option[String],
    lastSuccessAt: Option[String],
    stale: Boolean,
    sourceQuiet: Boolean,
    earlyNotices: Long,
    message: String
) derives Codec.AsObject

/** A row of `early_notice`. Times are UTC. */
final case class EarlyNotice(
    link: String,
    title: String,
    company: Option[String],
    product: Option[String],
    publishedAt: String,
    summary: Option[String],
    firstSeenAt: String
) derives Codec.AsObject

final case class Refresh(started: Boolean, message: String) derives Codec.AsObject

/** The recall feed: its state, a manual refresh and the early notices. */
object FeedRoutes extends RouteGroup:

  val DefaultDays = 30

  private val log = LoggerFactory.getLogger(getClass)

  val ensureTables: ConnectionIO[Unit] = FeedStore.ensureTables

  private def utc(t: LocalDateTime): String =
    t.truncatedTo(ChronoUnit.SECONDS).toInstant(ZoneOffset.UTC).toString

  private def said(t: LocalDateTime): String = s"${t.toString.take(16).replace('T', ' ')} UTC"

  /** What to tell the person. Pure. `failed` is the message of the last run, when it failed. */
  def state(
      recalls: Long,
      open: Long,
      latest: Option[LocalDate],
      lastSuccess: Option[LocalDateTime],
      failed: Option[String],
      earlyNotices: Long,
      now: LocalDateTime
  ): FeedState =
    val current = Staleness.of(latest, lastSuccess, now)
    val because = failed.fold("")(m => s" The last try failed: $m.")
    val message =
      if recalls == 0 then
        s"No recalls are loaded. Do not rely on any check. Refresh to load the FDA list.$because"
      else if current.stale then
        val since = lastSuccess.fold("has not been checked with openFDA by this installation")(t =>
          s"was last updated ${said(t)}"
        )
        s"The recall list may be out of date: it $since. Check the connection, then refresh.$because"
      else if current.sourceQuiet then
        s"Checked ${lastSuccess.fold("")(said)}. The FDA's newest report is from " +
          s"${latest.fold("")(_.toString)}.$because"
      else
        s"Updated ${lastSuccess.fold("")(said)}. Newest FDA report: ${latest.fold("")(_.toString)}.$because"
    FeedState(
      recalls,
      open,
      latest.map(_.toString),
      lastSuccess.map(utc),
      current.stale,
      current.sourceQuiet,
      earlyNotices,
      message
    )

  private val runs: ConnectionIO[(Option[LocalDateTime], Option[String])] =
    Database.tablesExist("job_run").flatMap {
      case false => (Option.empty[LocalDateTime], Option.empty[String]).pure[ConnectionIO]
      case true  =>
        val name = RecallFeedJob.name
        (
          sql"SELECT MAX(ran_at) FROM job_run WHERE name = $name AND ok"
            .query[Option[Timestamp]]
            .unique
            .map(_.map(_.toLocalDateTime)),
          sql"SELECT ok, message FROM job_run WHERE name = $name ORDER BY run_no DESC LIMIT 1"
            .query[(Boolean, String)]
            .option
            .map(_.collect { case (false, message) => message.take(200).stripSuffix(".") })
        ).tupled
    }

  private def since(clock: Clock, days: Int): Timestamp =
    Timestamp.valueOf(LocalDateTime.now(clock).minusDays(days.toLong))

  private def query(clock: Clock): ConnectionIO[FeedState] =
    for
      counts <- (fr"SELECT COUNT(*), COUNT(CASE WHEN" ++ WatchRoutes.Open ++
        fr"THEN 1 END), MAX(report_date) FROM recall_notice").query[(Long, Long, Option[Date])].unique
      (recalls, open, latest) = counts
      last <- runs
      early <- sql"SELECT COUNT(*) FROM early_notice WHERE published_at >= ${since(clock, DefaultDays)}"
        .query[Long]
        .unique
    yield state(recalls, open, latest.map(_.toLocalDate), last._1, last._2, early, LocalDateTime.now(clock))

  private def notices(days: Int, clock: Clock): ConnectionIO[List[EarlyNotice]] =
    sql"""SELECT link, title, company, product, published_at, summary, first_seen_at FROM early_notice
          WHERE published_at >= ${since(clock, days)} ORDER BY published_at DESC, link"""
      .query[(String, String, Option[String], Option[String], Timestamp, Option[String], Timestamp)]
      .map((link, title, company, product, at, summary, seen) =>
        EarlyNotice(
          link,
          title,
          company,
          product,
          utc(at.toLocalDateTime),
          summary,
          utc(seen.toLocalDateTime)
        )
      )
      .to[List]

  private object DaysQ extends OptionalQueryParamDecoderMatcher[Int]("days")

  private val refreshing = new AtomicBoolean(false)

  /** Starts the jobs in the background unless a refresh or the scheduled load is already under way. */
  private def refresh(xa: Transactor[IO], jobs: List[Job]): IO[Refresh] =
    IO(!RecallFeedJob.running && refreshing.compareAndSet(false, true)).flatMap {
      case false => IO.pure(Refresh(false, "A refresh is already running."))
      case true  =>
        jobs
          .traverse_(Jobs.once(xa, _))
          .guarantee(IO(refreshing.set(false)))
          .start
          .as(Refresh(true, "Refresh started. The first load can take a few minutes."))
    }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] =
    routes(xa, Clock.systemUTC(), List[Job](RecallFeedJob, EarlyNoticeJob))

  def routes(xa: Transactor[IO], clock: Clock, jobs: List[Job]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "feed" =>
      Respond.published(xa, "recall_notice", "early_notice")(query(clock).map(Respond.json(Status.Ok, _)))
    case POST -> Root / "api" / "feed" / "refresh" =>
      refresh(xa, jobs)
        .flatMap(Respond.json(Status.Accepted, _))
        .handleErrorWith { e =>
          IO(log.error("refresh failed", e)) *> Respond.error(Status.InternalServerError, "internal error")
        }
    case GET -> Root / "api" / "early-notices" :? DaysQ(days) =>
      val wanted = days.getOrElse(DefaultDays).max(1).min(365)
      Respond.published(xa, "early_notice")(notices(wanted, clock).map(Respond.json(Status.Ok, _)))
  }
