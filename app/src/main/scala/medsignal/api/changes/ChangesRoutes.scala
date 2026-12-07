package medsignal.api.changes

import java.sql.Date
import java.time.LocalDate

import scala.util.Try

import cats.effect.IO
import doobie.*
import doobie.implicits.*
import medsignal.api.{ChangeEvent, Respond, RouteGroup}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*

/** `GET /api/changes?since=<yyyy-MM-dd>`: events on or after `since`, newest first; without `since`, the
  * events of the latest run date.
  */
object ChangesRoutes extends RouteGroup:

  private object SinceQ extends OptionalQueryParamDecoderMatcher[String]("since")

  private type Row = (Date, String, String, Option[String], Option[String], Option[String])

  private val select =
    fr"SELECT run_date, kind, object_key, rxcui, before_value, after_value FROM change_event"
  private val order = fr"ORDER BY run_date DESC, kind, object_key"

  def since(day: LocalDate): ConnectionIO[List[ChangeEvent]] =
    (select ++ fr"WHERE run_date >= ${Date.valueOf(day)}" ++ order).query[Row].map(toEvent).to[List]

  val latest: ConnectionIO[List[ChangeEvent]] =
    (select ++ fr"WHERE run_date = (SELECT MAX(run_date) FROM change_event)" ++ order)
      .query[Row]
      .map(toEvent)
      .to[List]

  private def toEvent(r: Row): ChangeEvent = ChangeEvent(r._1.toLocalDate, r._2, r._3, r._4, r._5, r._6)

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "changes" :? SinceQ(text) =>
      text.map(t => Try(LocalDate.parse(t)).toOption) match
        case Some(None)      => Respond.error(Status.BadRequest, "since must be a date yyyy-MM-dd")
        case Some(Some(day)) =>
          Respond.published(xa, "change_event")(since(day).map(Respond.json(Status.Ok, _)))
        case None => Respond.published(xa, "change_event")(latest.map(Respond.json(Status.Ok, _)))
  }
