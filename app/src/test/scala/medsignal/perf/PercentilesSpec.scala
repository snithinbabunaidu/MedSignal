package medsignal.perf

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PercentilesSpec extends AnyFlatSpec with should.Matchers:

  import Percentiles.*

  behavior of "Percentiles"

  it should "give 95 as p95 of 1..100" in {
    percentile((1L to 100L).toVector, 95) shouldBe Some(95L)
  }

  it should "give 20 as p50 of (10, 20, 30)" in {
    percentile(Vector(10L, 20L, 30L), 50) shouldBe Some(20L)
  }

  it should "give the maximum as p100" in {
    percentile(Vector(3L, 7L, 42L), 100) shouldBe Some(42L)
  }

  it should "give None for an empty sample" in {
    percentile(Vector.empty, 95) shouldBe None
  }

  it should "give 0.5 as shareUnder(Vector(500, 900, 1500, 2000), 1000)" in {
    shareUnder(Vector(500L, 900L, 1500L, 2000L), 1000) shouldBe 0.5
  }
