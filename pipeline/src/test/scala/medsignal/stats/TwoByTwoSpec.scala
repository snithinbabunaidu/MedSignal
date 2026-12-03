package medsignal.stats

import cats.syntax.all._
import medsignal.stats.Disproportionality.{chiSquare, prr, ror}
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks

class TwoByTwoSpec extends AnyFlatSpec with should.Matchers with ScalaCheckPropertyChecks {

  private val cell: Gen[Long] = Gen.choose(1L, 100000L)
  private val table: Gen[TwoByTwo] =
    Gen.zip(cell, cell, cell, cell).map { case (a, b, c, d) => TwoByTwo(a, b, c, d) }

  /** (total, drug, reaction, both) of a table. */
  private def marginals(t: TwoByTwo): (Long, Long, Long, Long) = (t.n, t.a + t.b, t.a + t.c, t.a)

  behavior of "TwoByTwo"

  it should "add its cells for n" in {
    TwoByTwo(300, 9700, 1000, 99000).n shouldBe 110000L
  }

  it should "be built from marginals" in {
    TwoByTwo.fromMarginals(110000, 10000, 1300, 300) shouldBe Some(TwoByTwo(300, 9700, 1000, 99000))
  }

  it should "refuse impossible marginals" in {
    TwoByTwo.fromMarginals(100, 10, 5, 8) shouldBe None // more cases with both than with the reaction
    TwoByTwo.fromMarginals(10, 8, 8, 3) shouldBe None // drug and reaction together exceed the total
    TwoByTwo.fromMarginals(100, 10, 5, -1) shouldBe None // negative count
  }

  it should "round-trip through its own marginals" in forAll(table) { t =>
    val (total, drug, reaction, both) = marginals(t)
    TwoByTwo.fromMarginals(total, drug, reaction, both) shouldBe Some(t)
  }

  it should "make fromMarginals additive" in forAll(table, table) { (x, y) =>
    val (xt, xd, xr, xb) = marginals(x)
    val (yt, yd, yr, yb) = marginals(y)
    TwoByTwo.fromMarginals(xt + yt, xd + yd, xr + yr, xb + yb) shouldBe Some(x |+| y)
  }

  it should "give the same statistics for a table split across quarters and combined as for the whole" in
    forAll(Gen.nonEmptyListOf(table)) { quarters =>
      val whole =
        TwoByTwo(quarters.map(_.a).sum, quarters.map(_.b).sum, quarters.map(_.c).sum, quarters.map(_.d).sum)
      val combined = quarters.combineAll
      val reordered = quarters.reverse.combineAll
      combined shouldBe whole
      reordered shouldBe whole
      prr(combined).get shouldBe prr(whole).get +- 1e-9
      ror(combined).get shouldBe ror(whole).get +- 1e-9
      chiSquare(combined).get shouldBe chiSquare(whole).get +- 1e-9
    }

  it should "restore a table when a contribution is added and then removed" in forAll(table, table) {
    (x, y) =>
      ((x |+| y) |-| y) shouldBe x
      (x |+| y.inverse()) shouldBe (x |-| y)
  }

  it should "give running totals as a prefix sum over quarters" in {
    val quarters = List(TwoByTwo(1, 9, 10, 80), TwoByTwo(2, 8, 20, 70), TwoByTwo(0, 5, 5, 90))
    val asOf = quarters.scanLeft(TwoByTwo.group.empty)(_ |+| _).tail
    asOf shouldBe List(TwoByTwo(1, 9, 10, 80), TwoByTwo(3, 17, 30, 150), TwoByTwo(3, 22, 35, 240))
  }
}
