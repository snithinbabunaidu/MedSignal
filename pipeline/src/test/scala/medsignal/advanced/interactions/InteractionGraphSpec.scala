package medsignal.advanced.interactions

import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class InteractionGraphSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import InteractionFixture._
  import spark.implicits._

  private lazy val built =
    Interactions
      .build(
        CaseDrugs.toDS(),
        CaseReactions.toDS(),
        Formulary.toDS(),
        Stats.toDS(),
        DrugTotals.toDS(),
        ReactionTotals.toDS(),
        QuarterTotals.toDS(),
        Settings
      )
      .collect()
      .toSeq

  private def found(signals: Seq[InteractionSignal]): Set[(String, String, String)] =
    InteractionGraph
      .find(InteractionGraph.graph(signals.toDS(), Formulary.toDS()))
      .as[(String, String, String)]
      .collect()
      .toSet

  private def signal(term: String, pairPrr: Double, prrA: Option[Double], prrB: Option[Double]) =
    InteractionSignal(
      A,
      B,
      term,
      40L,
      10L,
      30L,
      100L,
      1000L,
      pairPrr,
      20.0,
      prrA,
      prrB,
      Interactions.ratio(pairPrr, prrA, prrB)
    )

  behavior of "InteractionGraph.find"

  it should "find the same (A, B, T) as the join version" in {
    found(built) shouldBe Set((A, B, T))
  }

  it should "not match when the pair edge is for another term" in {
    // the pair passes the screen for RASH only; both drugs have low PRRs for SYNCOPE as well
    val signals = Seq(signal("RASH", 4.0, Some(2.5), Some(1.0)), signal("SYNCOPE", 1.5, Some(1.0), Some(1.0)))
    found(signals) shouldBe empty
    found(signals :+ signal("TREMOR", 4.0, Some(1.2), Some(1.0))) shouldBe Set((A, B, "TREMOR"))
  }

  it should "treat a single PRR that is not defined as the join version does" in {
    val oneMissing = signal("RASH", 4.0, None, Some(1.0))
    val bothMissing = signal("SYNCOPE", 4.0, None, None)
    val signals = Seq(oneMissing, bothMissing)
    found(signals) shouldBe Set((A, B, "RASH"))
    signals.filter(Interactions.isCandidate).map(_.term) shouldBe Seq("RASH")
  }

  it should "leave out a row under the chi-square screen" in {
    found(Seq(signal("RASH", 4.0, Some(1.0), Some(1.0)).copy(chiSquare = 3.9))) shouldBe empty
  }

  it should "give key sets equal to the join version's on the fixture" in {
    val signals = built.toDS()
    InteractionStage.graphKeys(signals, Formulary.toDS())._1 shouldBe InteractionStage.joinKeys(signals)
  }
}
