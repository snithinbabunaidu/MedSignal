package medsignal.stats

import medsignal.stats.Disproportionality._
import org.apache.commons.math3.distribution.GammaDistribution
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

class DisproportionalityPropertySpec extends AnyFlatSpec with should.Matchers with ScalaCheckPropertyChecks {

  implicit override val generatorDrivenConfig: PropertyCheckConfiguration =
    PropertyCheckConfiguration(minSuccessful = 500)

  private val cell: Gen[Long] = Gen.choose(1L, 100000L)
  private val table: Gen[TwoByTwo] =
    Gen.zip(cell, cell, cell, cell).map { case (a, b, c, d) => TwoByTwo(a, b, c, d) }

  /** The exact lower end of the 95% interval of the information component: log2 of the 2.5% point of a gamma
    * distribution with shape `a + 0.5` and rate `E + 0.5`. This is how published implementations compute it;
    * `ic025` is a closed-form approximation of it.
    */
  private def exactIc025(t: TwoByTwo): Double = {
    val gamma = new GammaDistribution(t.a.toDouble + 0.5, 1.0 / (expected(t) + 0.5))
    math.log(gamma.inverseCumulativeProbability(0.025)) / math.log(2.0)
  }

  behavior of "Disproportionality, for any table with every cell from 1 to 100,000"

  it should "give a PRR of 1 when the rates are equal" in forAll(cell, cell, Gen.choose(1L, 1000L)) {
    (x, y, k) =>
      prr(TwoByTwo(k * x, k * y, x, y)).get shouldBe 1.0 +- 1e-9
  }

  it should "put the point estimate inside the interval" in forAll(table) { t =>
    val (lower, upper) = rorInterval(t).get
    lower should be <= ror(t).get
    upper should be >= ror(t).get
    lower should be > 0.0
  }

  it should "never give a negative chi-square" in forAll(table) { t =>
    chiSquare(t).get should be >= 0.0
  }

  it should "put ic025 below the information component" in forAll(table) { t =>
    ic025(t) should be < informationComponent(t)
  }

  it should "never lower PRR when a rises" in forAll(table, Gen.choose(1L, 100000L)) { (t, more) =>
    prr(t.copy(a = t.a + more)).get should be >= prr(t).get
  }

  it should "agree with the odds ratio on which side of 1 the PRR is" in forAll(table) { t =>
    math.signum(prr(t).get - 1.0) shouldBe math.signum(ror(t).get - 1.0)
  }

  it should "make a candidate only of a table that passes all three thresholds" in forAll(table) { t =>
    isCandidate(t) shouldBe (t.a >= 3 && prr(t).get >= 2.0 && chiSquare(t).get >= 4.0)
  }

  it should "keep ic025 within 0.05 of the exact lower bound, and never above it, for three or more cases" in
    forAll(table.suchThat(_.a >= 3)) { t =>
      val exact = exactIc025(t)
      ic025(t) shouldBe exact +- 0.05
      ic025(t) should be <= exact
    }
}
