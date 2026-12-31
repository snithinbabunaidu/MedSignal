package medsignal.api.signals

import scala.util.Try

import cats.effect.IO
import doobie.*
import doobie.implicits.*
import medsignal.api.{Columns, CountScope, Respond, RouteGroup, SignalRow}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*

/** `GET /api/signals?class=&status=&labeled=&category=&limit=`: ranked signals with the drug's name and
  * class.
  *
  * The ranked list holds clinical reactions only. `category` shows the terms that are kept out of it:
  * `nonclinical`, one category such as `efficacy`, or `all`. A signal whose cases look like one source is not
  * ranked either: `clusters=flagged` shows those, `clusters=all` shows everything.
  */
object SignalsRoutes extends RouteGroup:

  val DefaultLimit: Int = 100
  val MaxLimit: Int = 1000

  private object ClassQ extends OptionalQueryParamDecoderMatcher[String]("class")
  private object StatusQ extends OptionalQueryParamDecoderMatcher[String]("status")
  private object LabeledQ extends OptionalQueryParamDecoderMatcher[String]("labeled")
  private object CategoryQ extends OptionalQueryParamDecoderMatcher[String]("category")
  private object ClustersQ extends OptionalQueryParamDecoderMatcher[String]("clusters")
  private object LimitQ extends OptionalQueryParamDecoderMatcher[String]("limit")

  def query(
      drugClass: Option[String],
      status: Option[String],
      labeled: Option[String],
      limit: Int,
      category: Option[String] = None,
      clusters: Option[String] = None
  ): ConnectionIO[List[SignalRow]] =
    val where = Fragments.whereAndOpt(
      drugClass.map(c => fr"d.drug_class = $c"),
      status.map(s => Columns.currentStatus ++ fr"= $s"),
      labeled.map(l => fr"s.labeled_status = $l"),
      categoryFilter(category),
      clusterFilter(clusters)
    )
    (fr"SELECT" ++ Columns.signal ++ fr"," ++ Columns.currentStatus ++ fr"," ++ Columns.noteColumns ++ fr", d.name, d.drug_class" ++
      fr"FROM signal s JOIN drug d ON d.rxcui = s.rxcui" ++ Columns.latestTriage ++ Columns.notes ++ where ++
      fr"ORDER BY s.score DESC NULLS LAST, s.rxcui, s.term LIMIT $limit")
      .query[(Columns.SignalColumns, String, Option[String])]
      .map((s, name, drugClass) => SignalRow(Columns.toSignal(s), name, drugClass))
      .to[List]

  private def clusterFilter(clusters: Option[String]): Option[Fragment] =
    clusters.filter(_.nonEmpty) match
      case Some("flagged") => Some(fr"f.rxcui IS NOT NULL")
      case Some("all")     => None
      case _               => Some(fr"f.rxcui IS NULL")

  private def categoryFilter(category: Option[String]): Option[Fragment] =
    category.filter(_.nonEmpty).getOrElse("clinical") match
      case "clinical"    => Some(fr"tc.category IS NULL")
      case "nonclinical" => Some(fr"tc.category IS NOT NULL")
      case "all"         => None
      case one           => Some(fr"tc.category = $one")

  val scope: ConnectionIO[CountScope] =
    sql"SELECT COALESCE(SUM(cases), 0) FROM set_aside_total WHERE reason = 'many_drugs'"
      .query[Long]
      .unique
      .map(CountScope(_))

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "signals" / "scope" =>
      Respond.published(xa, "set_aside_total")(scope.map(Respond.json(Status.Ok, _)))
    case GET -> Root / "api" / "signals" :? ClassQ(c) +& StatusQ(s) +& LabeledQ(l) +& CategoryQ(
          k
        ) +& ClustersQ(f) +& LimitQ(
          n
        ) =>
      n.map(t => Try(t.toInt).toOption) match
        case Some(None) => Respond.error(Status.BadRequest, "limit must be a whole number")
        case parsed     =>
          val limit = parsed.flatten.getOrElse(DefaultLimit).min(MaxLimit).max(1)
          Respond.published(xa, "signal", "drug", "term_category", "set_aside", "pair_flag", "term_group")(
            query(c, s, l, limit, k, f).map(Respond.json(Status.Ok, _))
          )
  }
