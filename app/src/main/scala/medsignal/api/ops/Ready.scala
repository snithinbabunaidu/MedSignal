package medsignal.api.ops

import scala.concurrent.duration.*

import cats.effect.IO
import doobie.*
import doobie.implicits.*
import io.circe.Codec
import medsignal.api.{Database, Respond}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** The whole answer of `/api/ready`: no reason and no names, because it is open to anyone. */
final case class Readiness(status: String) derives Codec.AsObject

/** `GET /api/ready`: 200 when the database answers and the app's tables are there, else 503. */
object Ready:

  private val log = LoggerFactory.getLogger(getClass)

  /** Tables the app cannot work without, whatever was found at start. */
  val core: List[String] =
    List("triage_event", "recall_case_event", "site_upload", "site_formulary", "job_run")

  /** `core` and every table present now. Taken once at start, after the tables were created, so a table that
    * disappears later is noticed without a list to keep up to date here.
    */
  val expectedTables: ConnectionIO[List[String]] =
    sql"""SELECT LOWER(table_name) FROM information_schema.tables
          WHERE LOWER(table_schema) NOT IN ('information_schema', 'pg_catalog')"""
      .query[String]
      .to[List]
      .map(found => (core ++ found).distinct)

  def check(xa: Transactor[IO], expected: List[String], limit: FiniteDuration = 5.seconds): IO[Boolean] =
    Database
      .tablesExist(expected*)
      .transact(xa)
      // forget, not cancel: waiting for a connection cannot be interrupted
      .timeoutAndForget(limit)
      .flatTap(ok => IO.unlessA(ok)(IO(log.warn("not ready: a table is missing"))))
      .handleErrorWith(e => IO(log.warn("not ready: the database did not answer", e)).as(false))

  def routes(xa: Transactor[IO], expected: List[String] = core): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "ready" =>
      check(xa, expected).flatMap {
        case true  => Respond.json(Status.Ok, Readiness("ready"))
        case false => Respond.json(Status.ServiceUnavailable, Readiness("not ready"))
      }
  }
