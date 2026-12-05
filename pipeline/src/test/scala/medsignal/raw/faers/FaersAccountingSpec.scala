package medsignal.raw.faers

import cats.kernel.laws.discipline.CommutativeMonoidTests
import org.scalacheck.{Arbitrary, Gen}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should
import org.typelevel.discipline.scalatest.FunSuiteDiscipline
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

class FaersAccountingSpec
    extends AnyFunSuite
    with should.Matchers
    with FunSuiteDiscipline
    with ScalaCheckDrivenPropertyChecks {

  private val small: Gen[Long] = Gen.chooseNum(0L, 1000000L)

  private implicit val arbitraryTotals: Arbitrary[LineTotals] =
    Arbitrary(Gen.zip(small, small, small, small).map { case (a, b, c, d) => LineTotals(a, b, c, d) })

  private implicit val equalTotals: cats.kernel.Eq[LineTotals] = cats.kernel.Eq.fromUniversalEquals

  checkAll("LineTotals", CommutativeMonoidTests[LineTotals].commutativeMonoid)

  private val drug = FileCount("2024Q3", "faers_drug", "2024Q3/DRUG.txt", 7L, 6L, 1L)
  private val demo = FileCount("2024Q3", "faers_demo", "2024Q3/DEMO.txt", 7L, 7L, 0L)
  private val deleted = FileCount("2024Q3", "faers_deleted", "2024Q3/DELETED.txt", 5L, 5L, 0L, 1L)

  test("a file whose lines add up passes the check") {
    FaersAccounting.check(drug) shouldBe Right(drug)
  }

  test("a file that lost a line fails the check with its name and numbers") {
    FaersAccounting.check(drug.copy(rows = 5L)) shouldBe
      Left("2024Q3/DRUG.txt: 7 data lines, but 5 rows + 1 rejects = 6")
  }

  test("totals add the files up, per table and over all") {
    val counts = Seq(
      demo,
      drug,
      deleted,
      drug.copy(quarter = "2014Q3", file = "2014Q3/DRUG.txt", rejects = 0L, rows = 7L)
    )
    FaersAccounting.totals(counts) shouldBe LineTotals(26L, 25L, 1L, 1L)
    FaersAccounting.byTable(counts) shouldBe Seq(
      "faers_demo" -> LineTotals(7L, 7L, 0L, 0L),
      "faers_drug" -> LineTotals(14L, 13L, 1L, 0L),
      "faers_deleted" -> LineTotals(5L, 5L, 0L, 1L)
    )
    FaersAccounting.totals(Seq.empty) shouldBe LineTotals(0L, 0L, 0L, 0L)
  }

  test("the reject rate is rejects over data lines, and 0 for no lines") {
    LineTotals(200L, 199L, 1L, 0L).rejectRate shouldBe 0.005
    LineTotals(0L, 0L, 0L, 0L).rejectRate shouldBe 0.0
  }

  test("the Markdown table has one line per file and says whether it balances") {
    FaersAccounting.markdown(Seq(drug, drug.copy(rows = 5L))).split("\n").toSeq shouldBe Seq(
      "| Quarter | Table | File | Lines | Rows | Rejects | Lines = rows + rejects |",
      "|---|---|---|---|---|---|---|",
      "| 2024Q3 | faers_drug | 2024Q3/DRUG.txt | 7 | 6 | 1 | yes |",
      "| 2024Q3 | faers_drug | 2024Q3/DRUG.txt | 7 | 5 | 1 | NO |"
    )
  }

  test("for any counts, a file balances exactly when lines equal rows plus rejects") {
    forAll(small, small, small) { (lines, rows, rejects) =>
      val count = FileCount("2024Q3", "faers_reac", "2024Q3/REAC.txt", lines, rows, rejects)
      FaersAccounting.check(count).isRight shouldBe (lines == rows + rejects)
    }
  }
}
