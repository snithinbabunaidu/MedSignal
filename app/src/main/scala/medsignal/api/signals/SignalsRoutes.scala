package medsignal.api.signals

import scala.util.Try

import cats.effect.IO
import doobie.*
import doobie.implicits.*
import medsignal.api.{Columns, Respond, RouteGroup, SignalRow}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*

/** `GET /api/signals?class=&status=&labeled=&limit=`: ranked signals with the drug's name and class. */
object SignalsRoutes extends RouteGroup:

  val DefaultLimit: Int = 100
  val MaxLimit: Int = 1000

  private object ClassQ extends OptionalQueryParamDecoderMatcher[String]("class")
  private object StatusQ extends OptionalQueryParamDecoderMatcher[String]("status")
  private object LabeledQ extends OptionalQueryParamDecoderMatcher[String]("labeled")
  private object LimitQ extends OptionalQueryParamDecoderMatcher[String]("limit")

  def query(
      drugClass: Option[String],
      status: Option[String],
      labeled: Option[String],
      limit: Int
  ): ConnectionIO[List[SignalRow]] =
    val where = Fragments.whereAndOpt(
      drugClass.map(c => fr"d.drug_class = $c"),
      status.map(s => Columns.currentStatus ++ fr"= $s"),
      labeled.map(l => fr"s.labeled_status = $l")
    )
    (fr"SELECT" ++ Columns.signal ++ fr"," ++ Columns.currentStatus ++ fr", d.name, d.drug_class" ++
      fr"FROM signal s JOIN drug d ON d.rxcui = s.rxcui" ++ Columns.latestTriage ++ where ++
      fr"ORDER BY s.score DESC NULLS LAST, s.rxcui, s.term LIMIT $limit")
      .query[(Columns.SignalColumns, String, Option[String])]
      .map((s, name, drugClass) => SignalRow(Columns.toSignal(s), name, drugClass))
      .to[List]

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "signals" :? ClassQ(c) +& StatusQ(s) +& LabeledQ(l) +& LimitQ(n) =>
      n.map(t => Try(t.toInt).toOption) match
        case Some(None) => Respond.error(Status.BadRequest, "limit must be a whole number")
        case parsed     =>
          val limit = parsed.flatten.getOrElse(DefaultLimit).min(MaxLimit).max(1)
          Respond.published(xa, "signal", "drug")(query(c, s, l, limit).map(Respond.json(Status.Ok, _)))
  }
