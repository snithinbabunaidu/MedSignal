package medsignal.stats

import cats.kernel.Eq
import cats.kernel.laws.discipline.CommutativeGroupTests
import org.scalacheck.{Arbitrary, Gen}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.prop.Configuration
import org.typelevel.discipline.scalatest.FunSuiteDiscipline

/**
 * The laws that let counts be added across partitions and quarters in any order and grouping, and
 * let a contribution be taken away again.
 */
class TwoByTwoLawsSpec extends AnyFunSuite with FunSuiteDiscipline with Configuration {

  // far above any FAERS count, and three of them still fit in a Long
  private val cell: Gen[Long] = Gen.choose(0L, 1000000000000L)

  implicit val arbitraryTable: Arbitrary[TwoByTwo] =
    Arbitrary(Gen.zip(cell, cell, cell, cell).map { case (a, b, c, d) => TwoByTwo(a, b, c, d) })

  implicit val eqTable: Eq[TwoByTwo] = Eq.fromUniversalEquals

  checkAll("TwoByTwo", CommutativeGroupTests[TwoByTwo].commutativeGroup)
}
