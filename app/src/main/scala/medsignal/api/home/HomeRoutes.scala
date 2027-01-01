package medsignal.api.home

import java.sql.Timestamp
import java.time.{Clock, LocalDate, LocalDateTime}

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import medsignal.api.{Database, Respond, RouteGroup}
import medsignal.api.alerts.Decisions
import medsignal.api.feed.{RecallFeedJob, Staleness}
import medsignal.api.purchases.{Concern, SiteImpact}
import medsignal.api.recall.{CaseEvent, CaseRules}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** `GET /api/home`: everything the home page shows, in one request. The tables of other parts may be missing,
  * so each section is read on its own and left out when it cannot be read.
  */
object HomeRoutes extends RouteGroup:

  private val log = LoggerFactory.getLogger(getClass)

  val ensureTables: ConnectionIO[Unit] = doobie.FC.unit

  private def section[A](xa: Transactor[IO], tables: String*)(query: ConnectionIO[A]): IO[Option[A]] =
    Database
      .tablesExist(tables*)
      .flatMap(ok => if ok then query.map(Option(_)) else Option.empty[A].pure[ConnectionIO])
      .transact(xa)
      .handleErrorWith(e => IO(log.error(s"home: could not read ${tables.mkString(", ")}", e)).as(None))

  private def count(query: Fragment): ConnectionIO[Int] = query.query[Int].unique

  private def any(table: Fragment): ConnectionIO[Boolean] =
    count(fr"SELECT COUNT(*) FROM" ++ table).map(_ > 0)

  private val cases: ConnectionIO[Map[String, List[CaseEvent]]] =
    Database.tablesExist("recall_case_event").flatMap {
      case false => Map.empty[String, List[CaseEvent]].pure[ConnectionIO]
      case true  =>
        sql"""SELECT recall_number, step, assessment, note, user_name, recorded_at
              FROM recall_case_event ORDER BY event_no"""
          .query[(String, String, Option[String], Option[String], String, Timestamp)]
          .to[List]
          .map(_.groupMap(_._1)(r => CaseEvent(r._2, r._3, r._4, r._5, r._6.toLocalDateTime.toString)))
    }

  /** As the alerts part counts them: waiting means neither acknowledged nor resolved. */
  private def alerts(now: Timestamp): ConnectionIO[AlertFigures] =
    val waiting = fr"""FROM alert a WHERE NOT EXISTS (SELECT 1 FROM alert_event e
      WHERE e.alert_id = a.alert_id AND e.step IN ('acknowledged', 'resolved'))"""
    (
      count(fr"SELECT COUNT(*)" ++ waiting),
      count(fr"SELECT COUNT(*)" ++ waiting ++ fr"AND a.due_at <= $now")
    ).mapN(AlertFigures.apply)

  /** The newest request of each unit for a recall says where the unit stands, as the pulls part reads it. */
  private def pulls(now: Timestamp): ConnectionIO[PullFigures] =
    val waiting = fr"""FROM pull_task t
      WHERE t.task_id IN (SELECT MAX(task_id) FROM pull_task GROUP BY recall_number, unit_id)
      AND NOT EXISTS (SELECT 1 FROM pull_event e
        WHERE e.task_id = t.task_id AND e.step IN ('confirmed', 'cancelled'))"""
    (
      count(fr"SELECT COUNT(*)" ++ waiting),
      count(fr"SELECT COUNT(*)" ++ waiting ++ fr"AND t.due_at < $now"),
      count(fr"SELECT COUNT(DISTINCT t.unit_id)" ++ waiting)
    ).mapN(PullFigures.apply)

  private def newestReport: ConnectionIO[Option[LocalDate]] =
    sql"SELECT MAX(report_date) FROM recall_notice".query[Option[LocalDate]].unique

  private val lastSuccess: ConnectionIO[Option[Timestamp]] =
    sql"SELECT MAX(ran_at) FROM job_run WHERE ok AND name = ${RecallFeedJob.name}"
      .query[Option[Timestamp]]
      .unique

  private def notices(since: Timestamp): ConnectionIO[NoticeFigures] =
    val recent = fr"FROM early_notice WHERE COALESCE(published_at, first_seen_at) >= $since"
    (
      count(fr"SELECT COUNT(*)" ++ recent),
      (fr"SELECT title, company, link, published_at" ++ recent ++
        fr"ORDER BY COALESCE(published_at, first_seen_at) DESC LIMIT 3")
        .query[(String, Option[String], String, Option[Timestamp])]
        .map((title, company, link, at) =>
          NoticeHead(title, company, link, at.map(_.toLocalDateTime.toString))
        )
        .to[List]
    ).mapN(NoticeFigures.apply)

  /** Drugs of the formulary with a current shortage; none until the shortage list has been loaded. */
  private val shortages: ConnectionIO[Option[Int]] =
    count(sql"SELECT COUNT(*) FROM shortage_load").flatMap {
      case 0 => Option.empty[Int].pure[ConnectionIO]
      case _ =>
        (
          sql"SELECT generic_name, ndc9 FROM shortage WHERE is_current AND status = 'Current'"
            .query[(String, Option[String])]
            .to[List],
          sql"SELECT name, ndc FROM site_formulary".query[(Option[String], Option[String])].to[List]
        ).mapN((listed, formulary) => Some(HomeRules.shortages(listed, formulary)))
    }

  def page(xa: Transactor[IO], clock: Clock, impact: ConnectionIO[List[Concern]]): IO[HomePage] =
    val now = LocalDateTime.now(clock)
    val at = Timestamp.valueOf(now)
    for
      recalls <- section(xa, "recall_notice", "recall_code")(
        (impact, cases).tupled.flatMap { (concerns, known) =>
          Decisions.fresh(concerns.map(_.recall)).map(HomeRules.recalls(concerns, known, _))
        }
      )
      alertFigures <- section(xa, "alert", "alert_event")(alerts(at))
      pullFigures <- section(xa, "pull_task", "pull_event")(pulls(at))
      openCases <- section(xa, "recall_case_event")(
        cases.map(_.values.count(events => !CaseRules.closed(events)))
      )
      report <- section(xa, "recall_notice")(newestReport)
      success <- section(xa, "job_run")(lastSuccess)
      early <- section(xa, "early_notice")(notices(Timestamp.valueOf(now.minusDays(7))))
      short <- section(xa, "shortage", "shortage_load", "site_formulary")(shortages)
      signals <- section(xa, "signal")(any(fr"signal"))
      users <- section(xa, "app_user")(count(sql"SELECT COUNT(*) FROM app_user").map(_ > 1))
      formulary <- section(xa, "site_formulary")(any(fr"site_formulary"))
      purchases <- section(xa, "purchase")(any(fr"purchase"))
      units <- section(xa, "unit")(any(fr"unit"))
      checked <- section(xa, "check_event")(any(fr"check_event"))
    yield
      val newest = report.flatten
      val succeeded = success.flatten.map(_.toLocalDateTime)
      val current = Staleness.of(newest, succeeded, now)
      HomePage(
        now.withNano(0).toString,
        recalls,
        alertFigures,
        pullFigures,
        openCases,
        Freshness(newest, succeeded.map(_.toString), current.stale, current.sourceQuiet),
        early,
        short.flatten,
        signals.getOrElse(false),
        Setup(users, formulary, purchases, units, checked)
      )

  def routes(xa: Transactor[IO]): HttpRoutes[IO] =
    val clock = Clock.systemUTC()
    // the date is read on every request
    routes(xa, clock, doobie.FC.delay(LocalDate.now(clock)).flatMap(SiteImpact.concerns(_)))

  def routes(xa: Transactor[IO], clock: Clock, impact: ConnectionIO[List[Concern]]): HttpRoutes[IO] =
    HttpRoutes.of[IO] { case GET -> Root / "api" / "home" =>
      page(xa, clock, impact).flatMap(Respond.json(Status.Ok, _))
    }
