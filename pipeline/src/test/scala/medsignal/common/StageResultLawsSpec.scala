package medsignal.common

import cats.kernel.Eq
import cats.kernel.laws.discipline.CommutativeMonoidTests
import org.scalacheck.{Arbitrary, Gen}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.prop.Configuration
import org.typelevel.discipline.scalatest.FunSuiteDiscipline

/** The laws that let run totals be added up in any order and grouping. */
class StageResultLawsSpec extends AnyFunSuite with FunSuiteDiscipline with Configuration {

  private val count: Gen[Long] = Gen.choose(0L, 1000000000L)
  private val date: Gen[Option[String]] =
    Gen.option(Gen.oneOf("20231231", "20240331", "20240630", "20240930"))

  implicit val arbitraryResult: Arbitrary[StageResult] = Arbitrary(for {
    rowsIn <- count
    rowsOut <- count
    rowsRejected <- count
    newest <- date
  } yield StageResult(rowsIn, rowsOut, rowsRejected, newest))

  implicit val eqResult: Eq[StageResult] = Eq.fromUniversalEquals

  checkAll("StageResult", CommutativeMonoidTests[StageResult].commutativeMonoid)
}
