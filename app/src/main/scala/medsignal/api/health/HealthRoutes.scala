package medsignal.api.health

import java.sql.Timestamp

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.{CheckResult, Columns, Database, ExtractionScore, Health, Respond, RouteGroup, RunMetric}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*

/** `GET /api/health`: the newest metrics row of each stage, the check results if published, and the
  * extraction scores, newest first.
  */
object HealthRoutes extends RouteGroup:

  val metrics: ConnectionIO[List[RunMetric]] =
    sql"""SELECT m.run_id, m.stage, m.rows_in, m.rows_out, m.rows_rejected, m.duration_ms,
                 m.newest_source_date, m.recorded_at
          FROM run_metrics m
          JOIN (SELECT stage, MAX(recorded_at) AS newest FROM run_metrics GROUP BY stage) x
            ON x.stage = m.stage AND x.newest = m.recorded_at
          ORDER BY m.stage"""
      .query[
        (
            Option[String],
            String,
            Option[Long],
            Option[Long],
            Option[Long],
            Option[Long],
            Option[String],
            Option[Timestamp]
        )
      ]
      .map(r => RunMetric(r._1, r._2, r._3, r._4, r._5, r._6, r._7, r._8.map(Columns.text)))
      .to[List]

  /** `check_result` is published only if C5 keeps check results; without it the list is empty. */
  val checks: ConnectionIO[List[CheckResult]] =
    Database.tablesExist("check_result").flatMap {
      case false => List.empty[CheckResult].pure[ConnectionIO]
      case true  =>
        sql"SELECT stage, \"check\", passed, message FROM check_result ORDER BY stage, \"check\""
          .query[CheckResult]
          .to[List]
    }

  val scores: ConnectionIO[List[ExtractionScore]] =
    Database.tablesExist("extraction_score").flatMap {
      case false => List.empty[ExtractionScore].pure[ConnectionIO]
      case true  =>
        sql"""SELECT extractor_version, precision_score, recall_score, negation_accuracy, scored_at
              FROM extraction_score ORDER BY scored_at DESC NULLS LAST, extractor_version"""
          .query[(String, Option[Double], Option[Double], Option[Double], Option[Timestamp])]
          .map(r => ExtractionScore(r._1, r._2, r._3, r._4, r._5.map(Columns.text)))
          .to[List]
    }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] { case GET -> Root / "api" / "health" =>
    Respond.published(xa, "run_metrics")(
      (metrics, checks, scores).mapN(Health.apply).map(Respond.json(Status.Ok, _))
    )
  }
