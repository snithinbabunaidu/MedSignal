package medsignal.stats

import medsignal.stats.Disproportionality._
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class DisproportionalitySpec extends AnyFlatSpec with should.Matchers with OptionValues {

  private val tolerance = 1e-3

  behavior of "Disproportionality"

  it should "match the worked example: 300 of 10,000 against 1% elsewhere" in {
    val t = TwoByTwo(300, 9700, 1000, 99000)
    prr(t).value shouldBe 3.0 +- 1e-9
    ror(t).value shouldBe 3.0619 +- tolerance
    val (lower, upper) = rorInterval(t).value
    lower shouldBe 2.6867 +- tolerance
    upper shouldBe 3.4894 +- tolerance
    chiSquare(t).value shouldBe 309.66 +- 0.01
    expected(t) shouldBe 118.18 +- 0.01
    informationComponent(t) shouldBe 1.3403 +- tolerance
    ic025(t) shouldBe 1.1495 +- tolerance
    isCandidate(t) shouldBe true
  }

  it should "handle small counts" in {
    val t = TwoByTwo(3, 7, 10, 980)
    prr(t).value shouldBe 29.7 +- tolerance
    chiSquare(t).value shouldBe 44.218 +- tolerance
    ror(t).value shouldBe 42.0 +- tolerance
    informationComponent(t) shouldBe 2.4739 +- tolerance
    ic025(t) shouldBe 0.4046 +- tolerance
    isCandidate(t) shouldBe true
  }

  it should "never make two cases a candidate" in {
    val t = TwoByTwo(2, 8, 10, 980)
    prr(t).value should be >= MinPrr
    chiSquare(t).value should be >= MinChiSquare
    isCandidate(t) shouldBe false
  }

  it should "not make a weak ratio or a weak chi-square a candidate" in {
    isCandidate(TwoByTwo(30, 970, 2000, 97000)) shouldBe false // PRR below 2
    isCandidate(TwoByTwo(3, 30, 20, 500)) shouldBe false       // PRR above 2, chi-square below 4
  }

  it should "give None, not an error, when c is zero" in {
    val t = TwoByTwo(5, 10, 0, 100)
    prr(t) shouldBe None
    ror(t) shouldBe None
    rorInterval(t) shouldBe None
    isCandidate(t) shouldBe false
    informationComponent(t).isInfinite shouldBe false
    informationComponent(t).isNaN shouldBe false
  }

  it should "give no odds ratio but a PRR when b is zero" in {
    val t = TwoByTwo(5, 0, 10, 100)
    ror(t) shouldBe None
    rorInterval(t) shouldBe None
    prr(t).value shouldBe 11.0 +- 1e-9
  }

  it should "give a PRR of zero and no interval when a is zero" in {
    val t = TwoByTwo(0, 10, 10, 100)
    prr(t) shouldBe Some(0.0)
    ror(t) shouldBe Some(0.0)
    rorInterval(t) shouldBe None
    isCandidate(t) shouldBe false
  }

  it should "give no interval when d is zero" in {
    rorInterval(TwoByTwo(5, 10, 10, 0)) shouldBe None
  }

  it should "give None for every Option and zero for the information component when all cells are zero" in {
    val t = TwoByTwo(0, 0, 0, 0)
    prr(t) shouldBe None
    chiSquare(t) shouldBe None
    ror(t) shouldBe None
    rorInterval(t) shouldBe None
    expected(t) shouldBe 0.0
    informationComponent(t) shouldBe 0.0
    isCandidate(t) shouldBe false
  }

  it should "give no chi-square when a marginal total is zero" in {
    chiSquare(TwoByTwo(0, 0, 10, 100)) shouldBe None // no cases with the drug
    chiSquare(TwoByTwo(0, 10, 0, 100)) shouldBe None // no cases with the reaction
    chiSquare(TwoByTwo(5, 10, 0, 0)) shouldBe None   // no cases without the drug
    chiSquare(TwoByTwo(5, 0, 10, 0)) shouldBe None   // no cases without the reaction
  }

  it should "give no signal for equal rates" in {
    val t = TwoByTwo(10, 90, 100, 900)
    prr(t).value shouldBe 1.0 +- 1e-9
    ror(t).value shouldBe 1.0 +- 1e-9
    chiSquare(t).value shouldBe 0.0
    isCandidate(t) shouldBe false
  }

  it should "not overflow on large counts" in {
    val t = TwoByTwo(50000, 2000000, 3000000, 15000000)
    val (lower, upper) = rorInterval(t).value
    val positive = Seq(prr(t).value, chiSquare(t).value, ror(t).value, lower, upper, expected(t))
    all(positive) should be > 0.0
    (positive ++ Seq(informationComponent(t), ic025(t))).foreach { x =>
      x.isNaN shouldBe false
      x.isInfinite shouldBe false
    }
    // the product of the four marginal totals is about 1e27, far beyond Long
    chiSquare(t).value shouldBe 2.888e5 +- 1e3
  }
}
