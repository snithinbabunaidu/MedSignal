package medsignal.api.signals

import scala.util.Try

import cats.data.NonEmptyList
import cats.effect.IO
import doobie.*
import doobie.implicits.*
import medsignal.api.{Columns, CountScope, Respond, RouteGroup, SignalRow}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*

/** `GET /api/signals?class=&status=&labeled=&category=&drugs=&limit=`: ranked signals with the drug's name
  * and class. `drugs=ours` keeps to the site's own drug list, and `GET /api/signals/drugs` says what of that
  * list the signals cover.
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
  private object QueueQ extends OptionalQueryParamDecoderMatcher[String]("queue")
  private object DrugsQ extends OptionalQueryParamDecoderMatcher[String]("drugs")
  private object LimitQ extends OptionalQueryParamDecoderMatcher[String]("limit")

  /** The published tables the list reads. */
  val Tables: List[String] =
    List("signal", "drug", "term_category", "set_aside", "pair_flag", "term_group", "signal_priority")

  /** The default list is the review queue; asking for terms, clusters or dismissed signals it leaves out
    * lists everything.
    */
  private def queued(
      status: Option[String],
      category: Option[String],
      clusters: Option[String],
      queue: Option[String]
  ): Boolean =
    !queue.contains("all") && !status.contains("dismiss") &&
      category.forall(c => c.isEmpty || c == "clinical") && clusters.forall(_.isEmpty)

  /** The drugs of `OurDrugs`; no drug at all when none of the list is covered. */
  def drugIn(drugs: List[String]): Fragment =
    NonEmptyList.fromList(drugs).fold(fr"1 = 0")(Fragments.in(fr"s.rxcui", _))

  /** The drugs that `drugs=ours` keeps to; every drug without it, or where the site has no drug list. */
  def ours(drugs: Option[String]): ConnectionIO[Option[List[String]]] =
    if drugs.contains("ours") then OurDrugs.read.map(_.map(_.drugs)) else doobie.FC.pure(None)

  /** What the list and the count of it both read: the signals and everything said about them, filtered.
    *
    * @param drugs
    *   only these drugs, by rxcui; none means every drug
    */
  private def selection(
      drugClass: Option[String],
      status: Option[String],
      labeled: Option[String],
      category: Option[String],
      clusters: Option[String],
      queue: Option[String],
      drugs: Option[List[String]],
      also: Option[Fragment] = None
  ): Fragment =
    val where = Fragments.whereAndOpt(
      // before the first ranking every signal is listed
      Option.when(queued(status, category, clusters, queue))(
        fr"(p.queued OR NOT EXISTS (SELECT 1 FROM signal_priority))"
      ),
      // the pipeline takes a dismissed signal off the queue when it next runs, which may be never
      Option.when(queued(status, category, clusters, queue) && status.forall(_ == "open"))(
        Columns.currentStatus ++ fr"<> 'dismiss'"
      ),
      drugs.map(drugIn),
      drugClass.map(c => fr"d.drug_class = $c"),
      status.map(Columns.statusIs),
      labeled.map(l => fr"s.labeled_status = $l"),
      categoryFilter(category),
      clusterFilter(clusters),
      also
    )
    fr"FROM signal s JOIN drug d ON d.rxcui = s.rxcui" ++ Columns.latestTriage ++ Columns.notes ++ where

  def query(
      drugClass: Option[String],
      status: Option[String],
      labeled: Option[String],
      limit: Int,
      category: Option[String] = None,
      clusters: Option[String] = None,
      queue: Option[String] = None,
      drugs: Option[List[String]] = None
  ): ConnectionIO[List[SignalRow]] =
    val order =
      if queued(status, category, clusters, queue) then
        fr"ORDER BY p.tier NULLS LAST, s.score DESC NULLS LAST, s.rxcui, s.term"
      else fr"ORDER BY s.score DESC NULLS LAST, s.rxcui, s.term"
    (fr"SELECT" ++ Columns.signal ++ fr"," ++ Columns.currentStatus ++ fr"," ++ Columns.noteColumns ++ fr", d.name, d.drug_class" ++
      selection(drugClass, status, labeled, category, clusters, queue, drugs) ++ order ++ fr"LIMIT $limit")
      .query[(Columns.SignalColumns, String, Option[String])]
      .map((s, name, drugClass) => SignalRow(Columns.toSignal(s), name, drugClass))
      .to[List]
      .flatMap(CloseWordings.noteRows)

  /** How many signals the same list holds, with no limit. */
  def count(
      drugClass: Option[String],
      status: Option[String],
      labeled: Option[String],
      category: Option[String] = None,
      clusters: Option[String] = None,
      queue: Option[String] = None,
      drugs: Option[List[String]] = None
  ): ConnectionIO[Long] =
    (fr"SELECT COUNT(*)" ++ selection(drugClass, status, labeled, category, clusters, queue, drugs))
      .query[Long]
      .unique

  /** The drug and reaction of each signal of the default list with this label status that also meets `also`,
    * a condition on the row `s` of `signal`.
    */
  def pairs(
      labeled: Option[String],
      also: Fragment,
      drugs: Option[List[String]] = None
  ): ConnectionIO[List[(String, String)]] =
    (fr"SELECT s.rxcui, s.term" ++ selection(None, None, labeled, None, None, None, drugs, Some(also)))
      .query[(String, String)]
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
    case GET -> Root / "api" / "signals" / "drugs" =>
      Respond.published(xa, "signal", "drug")(OurDrugs.read.map(Respond.json(Status.Ok, _)))
    case GET -> Root / "api" / "signals" :? ClassQ(c) +& StatusQ(s) +& LabeledQ(l) +& CategoryQ(
          k
        ) +& ClustersQ(f) +& QueueQ(u) +& DrugsQ(o) +& LimitQ(n) =>
      n.map(t => Try(t.toInt).toOption) match
        case Some(None) => Respond.error(Status.BadRequest, "limit must be a whole number")
        case parsed     =>
          val limit = parsed.flatten.getOrElse(DefaultLimit).min(MaxLimit).max(1)
          Respond.published(xa, Tables*)(
            ours(o)
              .flatMap(query(c, s, l, limit, k, f, u, _))
              .map(Respond.json(Status.Ok, _))
          )
  }
