package medsignal.signals.signal

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

class ScoreSpec extends AnyFlatSpec with should.Matchers with ScalaCheckDrivenPropertyChecks {

  private val cap = 1.0

  behavior of "Score"

  it should "give the serious share" in {
    Score.seriousShare(30L, 40L) shouldBe 0.75
    Score.seriousShare(0L, 40L) shouldBe 0.0
    Score.seriousShare(0L, 0L) shouldBe 0.0
  }

  it should "multiply the components" in {
    Score.score(rorLower = 2.0, seriousShare = 0.5, growth4q = 0.25, growthCap = cap) shouldBe 3.75
  }

  it should "not lower the score for negative growth" in {
    Score.score(2.0, 0.5, -0.8, cap) shouldBe 3.0
    Score.growthFactor(-0.8, cap) shouldBe 1.0
  }

  it should "cap growth" in {
    Score.score(2.0, 0.5, 9.0, cap) shouldBe 6.0
    Score.growthFactor(9.0, cap) shouldBe 2.0
    Score.growthFactor(9.0, growthCap = 3.0) shouldBe 4.0
  }

  it should "stay between the base and four times the base, and never fall when a component rises" in {
    val share = Gen.choose(0.0, 1.0)
    val growth = Gen.choose(-5.0, 20.0)
    val base = Gen.choose(0.01, 500.0)
    forAll(base, share, growth, share, growth) { (rorLower, s1, g1, s2, g2) =>
      val low = Score.score(rorLower, math.min(s1, s2), math.min(g1, g2), cap)
      val high = Score.score(rorLower, math.max(s1, s2), math.max(g1, g2), cap)
      low should be >= rorLower
      high should be <= rorLower * 4.0 + 1e-9
      low should be <= high
    }
  }
}
