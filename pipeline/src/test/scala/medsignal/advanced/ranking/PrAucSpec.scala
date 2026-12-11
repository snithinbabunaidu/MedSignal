package medsignal.advanced.ranking

import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PrAucSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import RankingFixture._
  import spark.implicits._

  /** The noisy baseline of the separable fixture: (score, label). */
  private val Noisy: Seq[(Double, Double)] = Separable.map(e => (e.score, e.label))

  behavior of "PrAuc.averagePrecision"

  it should "give 1.0 for a perfect ranking" in {
    PrAuc.averagePrecision(Seq((0.9, 1.0), (0.8, 1.0), (0.3, 0.0), (0.1, 0.0))) shouldBe Some(1.0)
    PrAuc.averagePrecision(Separable.map(e => (e.rorLower, e.label))) shouldBe Some(1.0)
  }

  it should "give 0.8333 for labels 1, 0, 1, 0 ranked in that order" in {
    // precision 1/1 at the first positive and 2/3 at the second
    val ranked = Seq((4.0, 1.0), (3.0, 0.0), (2.0, 1.0), (1.0, 0.0))
    PrAuc.averagePrecision(ranked).getOrElse(0.0) shouldBe 0.8333 +- 1e-4
    PrAuc.averagePrecision(ranked.reverse) shouldBe PrAuc.averagePrecision(ranked)
  }

  it should "give one place to examples with the same prediction" in {
    PrAuc.averagePrecision(Seq((1.0, 0.0), (1.0, 1.0))) shouldBe Some(0.5)
    PrAuc.averagePrecision(Seq((1.0, 1.0), (1.0, 0.0))) shouldBe Some(0.5)
    // one positive at place 4 of 5
    PrAuc.averagePrecision(Seq((5.0, 0.0), (4.0, 0.0), (3.0, 0.0), (2.0, 1.0), (1.0, 0.0))) shouldBe Some(
      0.25
    )
  }

  it should "give none when there is no positive" in {
    PrAuc.averagePrecision(Seq((0.9, 0.0), (0.1, 0.0))) shouldBe None
    PrAuc.averagePrecision(Seq.empty) shouldBe None
  }

  it should "agree with the MLlib evaluator within 0.02 on the fixture" in {
    val pure = PrAuc.averagePrecision(Noisy).getOrElse(0.0)
    val mllib = PrAuc.mllib(Noisy.toDF("prediction", "label"))
    // the noisy baseline is neither perfect nor random
    pure should (be > 0.6 and be < 0.99)
    math.abs(pure - mllib) should be < 0.02
  }

  behavior of "PrAuc.interval"

  it should "contain the point estimate" in {
    val point = PrAuc.averagePrecision(Noisy).getOrElse(0.0)
    val interval = PrAuc.interval(Noisy, 200, 7200L)
    interval.map(_.resamples) shouldBe Some(200)
    interval.exists(i => i.lower <= point && point <= i.upper) shouldBe true
    interval.exists(i => i.lower < i.upper) shouldBe true
  }

  it should "give the same interval for the same seed" in {
    PrAuc.interval(Noisy, 100, 7200L) shouldBe PrAuc.interval(Noisy, 100, 7200L)
    PrAuc.interval(Noisy, 100, 7200L) should not be PrAuc.interval(Noisy, 100, 1L)
  }

  it should "leave out the resamples that hold no positive" in {
    // one positive among ten: a resample misses it with probability 0.9 to the tenth, about a third
    val one = (1 to 10).map(i => (i.toDouble, if (i == 7) 1.0 else 0.0))
    val interval = PrAuc.interval(one, 500, 7200L)
    interval.map(_.resamples).getOrElse(0) should (be > 250 and be < 400)
    PrAuc.interval(Seq((1.0, 0.0), (2.0, 0.0)), 50, 7200L) shouldBe None
    PrAuc.interval(Seq.empty, 50, 7200L) shouldBe None
  }

  behavior of "PrAuc.percentile"

  it should "take the nearest rank" in {
    val values = (1 to 100).map(_.toDouble)
    PrAuc.percentile(values, 0.025) shouldBe Some(3.0)
    PrAuc.percentile(values, 0.975) shouldBe Some(98.0)
    PrAuc.percentile(Vector(4.0), 0.025) shouldBe Some(4.0)
    PrAuc.percentile(Vector.empty, 0.5) shouldBe None
  }
}
