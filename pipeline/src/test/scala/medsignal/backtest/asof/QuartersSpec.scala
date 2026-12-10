package medsignal.backtest.asof

import java.sql.Date

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class QuartersSpec extends AnyFlatSpec with should.Matchers {

  behavior of "Quarters"

  it should "give 2024-09-30 as the end of 2024Q3" in {
    Quarters.endDate("2024Q3") shouldBe Some(Date.valueOf("2024-09-30"))
  }

  it should "give 2024-12-31 as the end of 2024Q4, and the right day in a leap year" in {
    Quarters.endDate("2024Q4") shouldBe Some(Date.valueOf("2024-12-31"))
    Quarters.endDate("2024Q1") shouldBe Some(Date.valueOf("2024-03-31"))
    Quarters.endDate("2024Q2") shouldBe Some(Date.valueOf("2024-06-30"))
  }

  it should "place 2024-08-15 in 2024Q3" in {
    Quarters.of(Date.valueOf("2024-08-15")) shouldBe "2024Q3"
    Quarters.of(Date.valueOf("2024-01-01")) shouldBe "2024Q1"
    Quarters.of(Date.valueOf("2024-12-31")) shouldBe "2024Q4"
  }

  it should "count two quarters between 2019Q3 and 2020Q1" in {
    (for (x <- Quarters.index("2020Q1"); y <- Quarters.index("2019Q3")) yield x - y) shouldBe Some(2)
  }

  it should "give an inclusive range in ascending order" in {
    Quarters.range("2019Q3", "2020Q2") shouldBe Seq("2019Q3", "2019Q4", "2020Q1", "2020Q2")
    Quarters.range("2020Q2", "2020Q2") shouldBe Seq("2020Q2")
    Quarters.range("2020Q2", "2019Q3") shouldBe empty
    Quarters.range("2020Q2", "soon") shouldBe empty
  }

  it should "reject 2024Q5 and other text" in {
    Quarters.parse("2024Q5") shouldBe None
    Quarters.parse("2024Q0") shouldBe None
    Quarters.parse("24Q1") shouldBe None
    Quarters.parse("2024Q3") shouldBe Some((2024, 3))
    Quarters.endDate("2024Q5") shouldBe None
  }

  it should "turn an index back into its quarter" in {
    Quarters
      .range("1999Q1", "2030Q4")
      .foreach(q => Quarters.index(q).map(Quarters.fromIndex) shouldBe Some(q))
    Quarters.range("2014Q3", "2026Q3").length shouldBe 49
  }
}
