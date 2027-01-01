package medsignal.api.drugs

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.{AdverseEventStat, Columns, Drug, DrugDetail, LabeledReaction, Respond, RouteGroup}
import medsignal.api.signals.CloseWordings
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*

/** `GET /api/drugs/{rxcui}`: the drug, its signals, counts by quarter and labeled reactions. */
object DrugsRoutes extends RouteGroup:

  def drug(rxcui: String): ConnectionIO[Option[Drug]] =
    sql"SELECT rxcui, name, drug_class, on_formulary FROM drug WHERE rxcui = $rxcui".query[Drug].option

  def detail(rxcui: String): ConnectionIO[Option[DrugDetail]] =
    drug(rxcui).flatMap {
      case None    => Option.empty[DrugDetail].pure[ConnectionIO]
      case Some(d) =>
        val signals =
          (fr"SELECT" ++ Columns.signal ++ fr"," ++ Columns.currentStatus ++ fr"," ++ Columns.noteColumns ++ fr"FROM signal s" ++
            Columns.latestTriage ++ Columns.notes ++ fr"WHERE s.rxcui = $rxcui ORDER BY s.score DESC NULLS LAST, s.term")
            .query[Columns.SignalColumns]
            .map(Columns.toSignal)
            .to[List]
            .flatMap(CloseWordings.note)
        val stats = sql"""SELECT rxcui, term, quarter, cases, serious_cases, death_cases, cumulative_cases
                          FROM adverse_event_stat WHERE rxcui = $rxcui ORDER BY term, quarter"""
          .query[AdverseEventStat]
          .to[List]
        val reactions = sql"""SELECT rxcui, set_id, version, term, extractor_version, loinc, passage,
                                     start_offset, end_offset, negated
                              FROM labeled_reaction WHERE rxcui = $rxcui ORDER BY term, set_id, version"""
          .query[LabeledReaction]
          .to[List]
        (signals, stats, reactions).mapN((s, c, r) => Some(DrugDetail(d, s, c, r)))
    }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "drugs" / rxcui =>
      Respond.published(
        xa,
        "drug",
        "signal",
        "adverse_event_stat",
        "labeled_reaction",
        "term_category",
        "set_aside",
        "pair_flag",
        "term_group",
        "signal_priority"
      )(
        detail(rxcui).map {
          case Some(found) => Respond.json(Status.Ok, found)
          case None        => Respond.error(Status.NotFound, s"unknown drug $rxcui")
        }
      )
  }
