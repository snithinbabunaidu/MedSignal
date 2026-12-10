package medsignal.api.trials

import java.nio.charset.StandardCharsets

import medsignal.api.{ApiError, ApiSpecBase}
import org.http4s.Status

/** Before the table is published: the A2 schema has no `trial_evidence`. */
class TrialsUnavailableSpec extends ApiSpecBase:

  behavior of "GET /api/drugs/{rxcui}/trials before the table is published"

  it should "answer 404 with an ApiError when the table is missing, so that the page hides the panel" in {
    val (status, json) = get("/api/drugs/6809/trials")
    status shouldBe Status.NotFound
    as[ApiError](json) shouldBe ApiError(TrialsRoutes.NotAvailable)
  }

class TrialsRoutesSpec extends ApiSpecBase:

  private def script(name: String): String =
    new String(getClass.getResourceAsStream(s"/V7/$name").readAllBytes(), StandardCharsets.UTF_8)

  runScript(script("schema.sql"))
  runScript(script("seed.sql"))

  private def trials(path: String): List[TrialEvidenceRow] =
    val (status, json) = get(path)
    status shouldBe Status.Ok
    as[List[TrialEvidenceRow]](json)

  behavior of "GET /api/drugs/{rxcui}/trials"

  it should "return the rows for the drug, most affected first" in {
    trials("/api/drugs/6809/trials").map(r => (r.term, r.trials, r.affected, r.atRisk)) shouldBe List(
      ("NAUSEA", 12L, 340L, 4100L),
      ("LACTIC ACIDOSIS", 2L, 3L, 900L)
    )
  }

  it should "filter by term ignoring case and spacing" in {
    trials("/api/drugs/6809/trials?term=lactic%20%20acidosis%20").map(_.term) shouldBe List("LACTIC ACIDOSIS")
    trials("/api/drugs/6809/trials?term=").map(_.term) should have length 2
  }

  it should "build trialUrl from exampleNctId" in {
    trials("/api/drugs/1373458/trials").map(r => (r.exampleNctId, r.seriousTrials, r.trialUrl)) shouldBe List(
      ("NCT01032629", 3L, "https://clinicaltrials.gov/study/NCT01032629")
    )
  }

  it should "give an empty list for an unknown drug or term" in {
    trials("/api/drugs/0000000/trials") shouldBe empty
    trials("/api/drugs/6809/trials?term=TOOTHACHE") shouldBe empty
  }
