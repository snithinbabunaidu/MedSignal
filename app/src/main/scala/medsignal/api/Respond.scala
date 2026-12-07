package medsignal.api

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.Encoder
import io.circe.syntax.*
import org.http4s.{Response, Status}
import org.http4s.circe.*
import org.slf4j.LoggerFactory

/** The common answers: JSON bodies, 503 before the first publish, 500 with the detail only in the log. */
object Respond:

  private val log = LoggerFactory.getLogger(getClass)

  val NotPublished: String = "serving database not published yet"

  def json[A: Encoder](status: Status, body: A): IO[Response[IO]] =
    IO.pure(Response[IO](status).withEntity(body.asJson))

  def error(status: Status, message: String): IO[Response[IO]] = json(status, ApiError(message))

  /** Runs `query` when `tables` exist, else answers 503. Database errors become 500. */
  def published[A](xa: Transactor[IO], tables: String*)(
      query: ConnectionIO[IO[Response[IO]]]
  ): IO[Response[IO]] =
    Database
      .tablesExist(tables*)
      .flatMap(ok => if ok then query else error(Status.ServiceUnavailable, NotPublished).pure[ConnectionIO])
      .transact(xa)
      .flatten
      .handleErrorWith { e =>
        IO(log.error("database error", e)) *> error(Status.InternalServerError, "internal error")
      }
