package medsignal.clean.cases

import java.sql.Date

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

class CaseDatesSpec extends AnyFlatSpec with should.Matchers with ScalaCheckDrivenPropertyChecks {

  private def date(text: String): Date = Date.valueOf(text)

  behavior of "CaseDates.parse"

  it should "parse a full date" in {
    CaseDates.parse(Some("20240815")) shouldBe Some(ParsedDate(date("2024-08-15"), isPartial = false))
    CaseDates.parse(Some(" 20240229 ")) shouldBe Some(ParsedDate(date("2024-02-29"), isPartial = false))
  }

  it should "parse year and month as the first day of the month, partial" in {
    CaseDates.parse(Some("202408")) shouldBe Some(ParsedDate(date("2024-08-01"), isPartial = true))
  }

  it should "parse year only as 1 January, partial" in {
    CaseDates.parse(Some("2024")) shouldBe Some(ParsedDate(date("2024-01-01"), isPartial = true))
  }

  it should "reject bad values" in {
    Seq("20241340", "20230230", "202413", "abc", "", "  ", "2024081", "20240815x", "18991231", "0000")
      .foreach { text =>
        withClue(s"'$text'")(CaseDates.parse(Some(text)) shouldBe None)
      }
    CaseDates.parse(None) shouldBe None
  }

  it should "read back every real date it is given as eight digits" in {
    val days =
      Gen.choose(date("1900-01-01").toLocalDate.toEpochDay, date("2099-12-31").toLocalDate.toEpochDay)
    forAll(days) { epochDay =>
      val local = java.time.LocalDate.ofEpochDay(epochDay)
      val text = f"${local.getYear}%04d${local.getMonthValue}%02d${local.getDayOfMonth}%02d"
      CaseDates.parse(Some(text)) shouldBe Some(ParsedDate(Date.valueOf(local), isPartial = false))
    }
  }

  behavior of "CaseDates.quarterOf"

  it should "compute quarters" in {
    CaseDates.quarterOf(date("2024-01-01")) shouldBe "2024Q1"
    CaseDates.quarterOf(date("2024-03-31")) shouldBe "2024Q1"
    CaseDates.quarterOf(date("2024-04-01")) shouldBe "2024Q2"
    CaseDates.quarterOf(date("2024-08-15")) shouldBe "2024Q3"
    CaseDates.quarterOf(date("2024-12-31")) shouldBe "2024Q4"
  }
}
