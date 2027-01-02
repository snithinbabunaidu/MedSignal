package medsignal.api.exposure

import scala.util.Try

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.Codec
import medsignal.api.{Columns, Database, Respond, RouteGroup}
import medsignal.api.signals.SignalsRoutes
import org.http4s.{HttpRoutes, Response, Status}
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** A signal's FAERS reports per 100,000 Medicare Part D claims in `year`. The rate is absent when the drug
  * had too few claims that year. It is a rough scale, not a rate in any population.
  */
final case class SignalExposure(rxcui: String, term: String, year: Int, reportsPer100kClaims: Option[Double])
    derives Codec.AsObject

/** `GET /api/exposure?class=&status=&labeled=&limit=`: the reporting rate of the signals that
  * `GET /api/signals` lists for the same query, in the same order. A signal without Part D data has no row.
  *
  * The table is optional: before the exposure stage has been published the answer is 404, which the Signals
  * page reads as "not available".
  */
object ExposureRoutes extends RouteGroup:

  val Table: String = "signal_exposure"
  val NotAvailable: String = "exposure not available"

  private val log = LoggerFactory.getLogger(getClass)

  private object ClassQ extends OptionalQueryParamDecoderMatcher[String]("class")
  private object StatusQ extends OptionalQueryParamDecoderMatcher[String]("status")
  private object LabeledQ extends OptionalQueryParamDecoderMatcher[String]("labeled")
  private object DrugsQ extends OptionalQueryParamDecoderMatcher[String]("drugs")
  private object LimitQ extends OptionalQueryParamDecoderMatcher[String]("limit")

  def query(
      drugClass: Option[String],
      status: Option[String],
      labeled: Option[String],
      limit: Int,
      drugs: Option[List[String]] = None
  ): ConnectionIO[List[SignalExposure]] =
    val where = Fragments.whereAndOpt(
      drugClass.map(c => fr"d.drug_class = $c"),
      status.map(Columns.statusIs),
      labeled.map(l => fr"s.labeled_status = $l"),
      drugs.map(SignalsRoutes.drugIn)
    )
    (fr"SELECT e.rxcui, e.term, e.data_year, e.reports_per_100k_claims FROM signal_exposure e" ++
      fr"JOIN signal s ON s.rxcui = e.rxcui AND s.term = e.term JOIN drug d ON d.rxcui = s.rxcui" ++
      Columns.latestTriage ++ where ++
      fr"ORDER BY s.score DESC NULLS LAST, s.rxcui, s.term LIMIT $limit")
      .query[SignalExposure]
      .to[List]

  private def answer(xa: Transactor[IO], rows: ConnectionIO[List[SignalExposure]]): IO[Response[IO]] =
    Database
      .tablesExist(Table)
      .transact(xa)
      .flatMap { exists =>
        if exists then Respond.published(xa, "signal", "drug")(rows.map(Respond.json(Status.Ok, _)))
        else Respond.error(Status.NotFound, NotAvailable)
      }
      .handleErrorWith { e =>
        IO(log.error("database error", e)) *> Respond.error(Status.InternalServerError, "internal error")
      }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "exposure" :? ClassQ(c) +& StatusQ(s) +& LabeledQ(l) +& DrugsQ(o) +& LimitQ(
          n
        ) =>
      n.map(t => Try(t.toInt).toOption) match
        case Some(None) => Respond.error(Status.BadRequest, "limit must be a whole number")
        case parsed     =>
          val limit = parsed.flatten.getOrElse(SignalsRoutes.DefaultLimit).min(SignalsRoutes.MaxLimit).max(1)
          answer(xa, SignalsRoutes.ours(o).flatMap(query(c, s, l, limit, _)))
  }
