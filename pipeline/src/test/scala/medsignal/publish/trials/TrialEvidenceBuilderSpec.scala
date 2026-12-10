package medsignal.publish.trials

import medsignal.common.SparkTestSession
import medsignal.raw.trials.TrialAdverseEvent
import medsignal.signals.signal.Signal
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class TrialEvidenceBuilderSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val Drug = "6809"

  private def row(
      nct: String,
      arm: String,
      term: String,
      affected: Long,
      atRisk: Long,
      serious: Boolean = false,
      rxcui: Option[String] = Some(Drug)
  ): TrialAdverseEvent = TrialAdverseEvent(nct, arm, rxcui, term, serious, affected, atRisk)

  private def build(rows: TrialAdverseEvent*): Map[(String, String), TrialEvidence] =
    TrialEvidenceBuilder.build(rows.toDS()).collect().map(e => (e.rxcui, e.term) -> e).toMap

  private def signal(rxcui: String, term: String): Signal =
    Signal(
      rxcui,
      term,
      3,
      97,
      30,
      9870,
      2.0,
      5.0,
      2.0,
      1.1,
      3.5,
      0.1,
      0.0,
      1.0,
      None,
      false,
      false,
      "unlabeled",
      None,
      None,
      None,
      Seq.empty,
      Signal.Open
    )

  behavior of "TrialEvidenceBuilder"

  it should "sum affected and at risk over arms" in {
    val e = build(
      row("NCT01", "metformin 500 mg", "NAUSEA", 5, 100),
      row("NCT01", "metformin 1000 mg", "NAUSEA", 9, 120)
    )
    (e((Drug, "NAUSEA")).affected, e((Drug, "NAUSEA")).atRisk) shouldBe ((14L, 220L))
  }

  it should "count distinct trials" in {
    val e = build(
      row("NCT01", "arm 1", "NAUSEA", 5, 100),
      row("NCT01", "arm 2", "NAUSEA", 6, 100),
      row("NCT02", "arm 1", "NAUSEA", 1, 50)
    )
    e((Drug, "NAUSEA")).trials shouldBe 2L
  }

  it should "not double count serious and other rows for one arm" in {
    val e = build(
      row("NCT01", "arm 1", "LACTIC ACIDOSIS", 2, 100, serious = true),
      row("NCT01", "arm 1", "LACTIC ACIDOSIS", 3, 100),
      row("NCT02", "arm 1", "LACTIC ACIDOSIS", 1, 40)
    )
    val got = e((Drug, "LACTIC ACIDOSIS"))
    (got.affected, got.atRisk, got.seriousTrials) shouldBe ((4L, 140L, 1L))
  }

  it should "normalize the term" in {
    val e = build(
      row("NCT01", "arm 1", "  Lactic   acidosis ", 2, 100),
      row("NCT02", "arm 1", "LACTIC ACIDOSIS", 1, 50)
    )
    e.keySet shouldBe Set((Drug, "LACTIC ACIDOSIS"))
    e((Drug, "LACTIC ACIDOSIS")).trials shouldBe 2L
  }

  it should "drop and count rows without rxcui, and rows with nobody at risk" in {
    val rows = Seq(
      row("NCT01", "arm 1", "NAUSEA", 5, 100),
      row("NCT02", "placebo", "NAUSEA", 4, 100, rxcui = None),
      row("NCT03", "arm 1", "NAUSEA", 0, 0)
    )
    build(rows: _*)((Drug, "NAUSEA")).trials shouldBe 1L
    TrialEvidenceBuilder.withoutRxcui(rows.toDS()) shouldBe 1L
  }

  it should "take as example the trial with the most affected, ties to the smallest nctId" in {
    val e = build(
      row("NCT03", "arm 1", "NAUSEA", 7, 100),
      row("NCT02", "arm 1", "NAUSEA", 4, 100),
      row("NCT02", "arm 2", "NAUSEA", 4, 100),
      row("NCT05", "arm 1", "DIZZINESS", 3, 100),
      row("NCT04", "arm 1", "DIZZINESS", 3, 100)
    )
    e((Drug, "NAUSEA")).exampleNctId shouldBe "NCT02"
    e((Drug, "DIZZINESS")).exampleNctId shouldBe "NCT04"
  }

  it should "give the share of signals with evidence and of trial terms that are FAERS terms" in {
    val evidence = TrialEvidenceBuilder.build(
      Seq(row("NCT01", "arm 1", "NAUSEA", 5, 100), row("NCT01", "arm 1", "Diabetic ketoacidosis", 1, 100))
        .toDS()
    )
    val signals = Seq(signal(Drug, "NAUSEA"), signal(Drug, "KETOACIDOSIS"), signal("1", "NAUSEA")).toDS()
    val m = TrialEvidenceBuilder.matchRate(evidence, signals)
    m shouldBe MatchRate(signals = 3, signalsWithEvidence = 1, terms = 2, termsMatched = 1)
    m.signalShare.get shouldBe (1.0 / 3) +- 1e-9
  }
}
