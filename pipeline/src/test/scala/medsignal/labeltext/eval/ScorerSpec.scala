package medsignal.labeltext.eval

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ScorerSpec extends AnyFlatSpec with should.Matchers {

  private def item(term: String, negated: Boolean = false) = Item("s", 1, "34084-4", term, negated)

  behavior of "Scorer.score"

  it should "count a worked example" in {
    val c = Scorer.score(
      Set(item("A"), item("B"), item("C", negated = true)),
      Set(item("A"), item("C", negated = true), item("D"))
    )
    (c.truePositives, c.falsePositives, c.falseNegatives) shouldBe ((2L, 1L, 1L))
    c.precision shouldBe 2.0 / 3.0
    c.recall shouldBe 2.0 / 3.0
    (c.negatedChecked, c.negatedCorrect) shouldBe ((1L, 1L))
    c.negationAccuracy shouldBe 1.0
  }

  it should "lower only negation accuracy for a missed negation" in {
    val c = Scorer.score(Set(item("C", negated = true)), Set(item("C")))
    c.truePositives shouldBe 1L
    c.precision shouldBe 1.0
    c.recall shouldBe 1.0
    c.negationAccuracy shouldBe 0.0
  }

  it should "count over-negation" in {
    Scorer.score(Set(item("C")), Set(item("C", negated = true))).overNegated shouldBe 1L
  }

  it should "give zeros, not NaN, for empty sets" in {
    val c = Scorer.score(Set.empty, Set.empty)
    (c.precision, c.recall, c.negationAccuracy) shouldBe ((0.0, 0.0, 0.0))
  }

  it should "keep sections apart" in {
    val c = Scorer.score(Set(item("A")), Set(item("A").copy(loinc = "34066-1")))
    (c.truePositives, c.falsePositives, c.falseNegatives) shouldBe ((0L, 1L, 1L))
  }

  it should "split the misses into false positives and false negatives, whatever the flags" in {
    val (fp, fn) = Scorer.misses(
      Set(item("A"), item("B"), item("C", negated = true)),
      Set(item("A", negated = true), item("C"), item("D"))
    )
    fp shouldBe Set(item("D"))
    fn shouldBe Set(item("B"))
  }

  it should "list the most frequent terms" in {
    Scorer.topTerms(Set(item("A"), item("A").copy(version = 2), item("B")), 1) shouldBe Seq(("A", 2))
  }
}
