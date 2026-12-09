package medsignal.advanced.interactioncheck

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PairSamplesSpec extends AnyFlatSpec with should.Matchers with V5Fixture {

  private val rxcuis = (1 to 30).map(i => f"$i%03d")

  behavior of "PairSamples"

  it should "take the top pairs of Interactions.topPairs, ordered" in {
    PairSamples.top(signals, 1) shouldBe Seq((drugB, warfarin))
    PairSamples.top(signals, 10).toSet shouldBe Set((drugB, warfarin), (drugA, warfarin))
  }

  it should "draw random pairs that are distinct, ordered and exclude the top pairs" in {
    val exclude = Set(("001", "002"), ("003", "004"))
    val drawn = PairSamples.randomFormulary(rxcuis, 100, 7200L, exclude)
    drawn should have size 100
    drawn.distinct should have size 100
    all(drawn.map { case (x, y) => x < y }) shouldBe true
    drawn.toSet.intersect(exclude) shouldBe empty
  }

  it should "give the same sample for the same seed" in {
    PairSamples.randomFormulary(rxcuis, 50, 7200L, Set.empty) shouldBe
      PairSamples.randomFormulary(rxcuis.reverse, 50, 7200L, Set.empty)
    PairSamples.randomFormulary(rxcuis, 50, 7200L, Set.empty) should not be
      PairSamples.randomFormulary(rxcuis, 50, 7201L, Set.empty)
  }

  it should "return all pairs when asked for more than exist" in {
    PairSamples.randomFormulary(Seq("3", "1", "2"), 10, 7200L, Set(("1", "2"))) shouldBe Seq(
      ("1", "3"),
      ("2", "3")
    )
    PairSamples.randomCoReported(signals, 10, 7200L, Set((drugB, warfarin))).toSet shouldBe
      Set((drugA, warfarin), (drugA, drugB), (drugC, drugD))
  }
}
