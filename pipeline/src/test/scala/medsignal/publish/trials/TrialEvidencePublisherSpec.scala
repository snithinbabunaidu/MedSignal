package medsignal.publish.trials

import medsignal.common.SparkTestSession
import medsignal.raw.reference.formulary.FormularyDrug
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class TrialEvidencePublisherSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val evidence = Seq(
    TrialEvidence("6809", "NAUSEA", 2, 14, 220, 0, "NCT01"),
    TrialEvidence("999999", "NAUSEA", 1, 3, 50, 1, "NCT09")
  ).toDS()

  private val formulary = Seq(FormularyDrug("6809", "metformin", "Hospital common", "fixture")).toDS()

  behavior of "TrialEvidencePublisher"

  it should "give a frame with exactly the serving columns" in {
    val publisher = new TrialEvidencePublisher
    TrialEvidencePublisher.scoped(evidence, formulary).columns.toSeq shouldBe publisher.columns
    publisher.columns shouldBe
      Seq("rxcui", "term", "trials", "affected", "at_risk", "serious_trials", "example_nct_id")
  }

  it should "exclude drugs that are not on the formulary" in {
    TrialEvidencePublisher.scoped(evidence, formulary).select("rxcui").as[String].collect().toSeq shouldBe
      Seq("6809")
  }
}
