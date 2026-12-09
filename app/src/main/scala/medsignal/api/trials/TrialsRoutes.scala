package medsignal.api.trials

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.Codec
import medsignal.api.{Database, Respond, RouteGroup}
import org.http4s.{HttpRoutes, Response, Status}
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** What posted clinical trial results say about one drug and reaction: in how many trials it was reported,
  * how many participants had it out of how many at risk, and one trial to read. A second opinion beside the
  * FAERS counts, not a proof. Terms are matched to FAERS terms exactly, so many trial terms never meet one.
  */
final case class TrialEvidenceRow(
    rxcui: String,
    term: String,
    trials: Long,
    affected: Long,
    atRisk: Long,
    seriousTrials: Long,
    exampleNctId: String,
    trialUrl: String
) derives Codec.AsObject

/** `GET /api/drugs/{rxcui}/trials?term=`: the drug's trial evidence, most affected first; only `term` when it
  * is given, compared trimmed and in upper case. An unknown drug or one without rows gives an empty list.
  *
  * The table is optional: before the trial evidence has been published the answer is 404, which the
  * drill-down reads as "hide the panel".
  */
object TrialsRoutes extends RouteGroup:

  val Table: String = "trial_evidence"
  val NotAvailable: String = "trial evidence not available"
  val StudyUrl: String = "https://clinicaltrials.gov/study/"

  private val log = LoggerFactory.getLogger(getClass)

  private object TermQ extends OptionalQueryParamDecoderMatcher[String]("term")

  def normalized(term: String): String = term.trim.replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT)

  def query(rxcui: String, term: Option[String]): ConnectionIO[List[TrialEvidenceRow]] =
    val where = Fragments.whereAndOpt(Some(fr"rxcui = $rxcui"), term.map(t => fr"term = ${normalized(t)}"))
    (fr"SELECT rxcui, term, trials, affected, at_risk, serious_trials, example_nct_id FROM trial_evidence" ++
      where ++ fr"ORDER BY affected DESC, term")
      .query[(String, String, Long, Long, Long, Long, String)]
      .map { case (r, t, n, affected, atRisk, serious, nct) =>
        TrialEvidenceRow(r, t, n, affected, atRisk, serious, nct, StudyUrl + nct)
      }
      .to[List]

  private def answer(xa: Transactor[IO], rows: ConnectionIO[List[TrialEvidenceRow]]): IO[Response[IO]] =
    Database
      .tablesExist(Table)
      .transact(xa)
      .flatMap { exists =>
        if exists then rows.transact(xa).flatMap(Respond.json(Status.Ok, _))
        else Respond.error(Status.NotFound, NotAvailable)
      }
      .handleErrorWith { e =>
        IO(log.error("database error", e)) *> Respond.error(Status.InternalServerError, "internal error")
      }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "drugs" / rxcui / "trials" :? TermQ(term) =>
      answer(xa, query(rxcui, term.filter(_.trim.nonEmpty)))
  }
