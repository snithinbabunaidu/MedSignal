package medsignal.signals.signal

import medsignal.stats.{Disproportionality, TwoByTwo}
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

class ScoreSpec extends AnyFlatSpec with should.Matchers with ScalaCheckDrivenPropertyChecks {

  private val cap = 1.0
  private val full = ScoreWeights(serious = 1.0, growth = 1.0, growthCap = cap)
  private val none = ScoreWeights(serious = 0.0, growth = 0.0, growthCap = cap)
  private val log2of1point5 = math.log(1.5) / math.log(2.0)
  private val log2of1point25 = math.log(1.25) / math.log(2.0)

  behavior of "Score"

  it should "give the serious share" in {
    Score.seriousShare(30L, 40L) shouldBe 0.75
    Score.seriousShare(0L, 40L) shouldBe 0.0
    Score.seriousShare(0L, 0L) shouldBe 0.0
  }

  it should "be IC025 alone when both weights are 0" in {
    Score.score(2.0, 1.0, 9.0, none) shouldBe 2.0
    Score.score(-0.7, 0.5, 0.25, none) shouldBe -0.7
    // half of each factor at half weight
    Score.score(2.0, 1.0, 1.0, ScoreWeights(0.5, 0.5, cap)) shouldBe 3.0 +- 1e-12
  }

  it should "add the components to IC025 on the log2 scale" in {
    Score.score(ic025 = 2.0, seriousShare = 0.5, growth4q = 0.25, full) shouldBe
      (2.0 + log2of1point5 + log2of1point25) +- 1e-12
    Score.score(2.0, 0.0, 0.0, full) shouldBe 2.0
  }

  it should "rank a signal of only serious cases one doubling higher, and one whose cases doubled another" in {
    Score.score(2.0, 1.0, 0.0, full) shouldBe 3.0 +- 1e-12
    Score.score(2.0, 1.0, 1.0, full) shouldBe 4.0 +- 1e-12
  }

  it should "not lower the score for negative growth" in {
    Score.score(2.0, 0.5, -0.8, full) shouldBe (2.0 + log2of1point5) +- 1e-12
    Score.growthFactor(-0.8, cap) shouldBe 1.0
  }

  it should "cap growth" in {
    Score.score(2.0, 0.5, 9.0, full) shouldBe (3.0 + log2of1point5) +- 1e-12
    Score.growthFactor(9.0, cap) shouldBe 2.0
    Score.growthFactor(9.0, growthCap = 3.0) shouldBe 4.0
  }

  it should "stay between the base and the base plus two, and never fall when a component rises, for any base" in {
    val share = Gen.choose(0.0, 1.0)
    val growth = Gen.choose(-5.0, 20.0)
    val base = Gen.choose(-10.0, 12.0)
    forAll(base, share, growth, share, growth) { (ic025, s1, g1, s2, g2) =>
      val low = Score.score(ic025, math.min(s1, s2), math.min(g1, g2), full)
      val high = Score.score(ic025, math.max(s1, s2), math.max(g1, g2), full)
      low should be >= ic025
      high should be <= ic025 + 2.0 + 1e-9
      low should be <= high
    }
  }

  it should "be computed from a stored signal's cells and components" in {
    val t = TwoByTwo(300L, 9700L, 1000L, 99000L)
    Score.of(300L, 9700L, 1000L, 99000L, seriousShare = 1.0, growth4q = 0.0, full) shouldBe
      (Disproportionality.ic025(t) + 1.0) +- 1e-12
    Disproportionality.ic025(t) shouldBe 1.15 +- 0.01
  }

  it should "rank a few cases with a huge odds ratio below many cases with a clear one" in {
    // 9 cases of a term reported 3 times without the drug, against 3,533 cases of a well-reported term
    val rare = Score.of(9L, 168L, 3L, 16532267L, 1.0, 0.0, full)
    val common = Score.of(3533L, 21920L, 16345L, 16490649L, 1.0, 0.0, full)
    rare should be < common
  }
}
