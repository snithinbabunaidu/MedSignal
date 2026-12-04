package medsignal.signals.signal

import medsignal.signals.counts.{DrugQuarterTotal, QuarterTotal}
import medsignal.stats.{Disproportionality, TwoByTwo}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class TrendSpec extends AnyFlatSpec with should.Matchers {

  private val eight = Seq("2023Q1", "2023Q2", "2023Q3", "2023Q4", "2024Q1", "2024Q2", "2024Q3", "2024Q4")
  private val lastFour = eight.takeRight(4)

  private def series(quarters: Seq[String], counts: Long*): Map[String, Long] = quarters.zip(counts).toMap

  behavior of "Trend.growth4q"

  it should "compare the last four quarters with the four before" in {
    // prior 10, recent 15
    Trend.growth4q(eight, series(eight, 2, 3, 2, 3, 4, 4, 4, 3)) shouldBe 0.5
  }

  it should "count growth from zero against one" in {
    Trend.growth4q(eight, series(lastFour, 1, 1, 1, 1)) shouldBe 4.0
  }

  it should "be negative when cases fall, and zero for an empty series" in {
    Trend.growth4q(eight, series(eight, 5, 5, 5, 5, 1, 1, 1, 1)) shouldBe -0.8
    Trend.growth4q(eight, Map.empty) shouldBe 0.0
  }

  it should "use what exists with fewer than eight quarters, and give 0 with fewer than five" in {
    val six = eight.takeRight(6)
    // prior is the two quarters before the last four: 2 + 2
    Trend.growth4q(six, series(six, 2, 2, 2, 2, 2, 2)) shouldBe 1.0
    Trend.growth4q(lastFour, series(lastFour, 1, 9, 9, 9)) shouldBe 0.0
  }

  behavior of "Trend.spike"

  it should "find a jump in the last four quarters" in {
    Trend.spike(lastFour, series(lastFour, 2, 2, 9, 3), minCases = 5L, ratio = 3.0) shouldBe true
    Trend.spike(lastFour, series(lastFour, 4, 5, 6, 7), 5L, 3.0) shouldBe false
    // 4 is four times the quarter before but below the minimum of 5
    Trend.spike(lastFour, series(lastFour, 1, 4, 1, 1), 5L, 3.0) shouldBe false
  }

  it should "ignore a jump before the last four quarters, and compare with the quarter before" in {
    Trend.spike(eight, series(eight, 1, 30, 30, 30, 30, 30, 30, 30), 5L, 3.0) shouldBe false
    // the first of the last four is compared with the quarter before it
    Trend.spike(eight, series(eight, 0, 0, 0, 2, 6, 6, 6, 6), 5L, 3.0) shouldBe true
    Trend.spike(eight, series(eight, 0, 0, 0, 3, 6, 6, 6, 6), 5L, 3.0) shouldBe false
    Trend.spike(lastFour, series(lastFour, 0, 0, 0, 5), 5L, 3.0) shouldBe true
  }

  behavior of "Trend.firstFlagged"

  private val quarters = Seq("2024Q1", "2024Q2", "2024Q3", "2024Q4")
  private val total = series(quarters, 1000, 1000, 1000, 1000)
  private val drug = series(quarters, 20, 20, 20, 20)
  private val reaction = series(quarters, 10, 10, 10, 10)

  it should "return the first quarter at which the running counts pass the screen" in {
    // one case a quarter: a reaches 3 in the third quarter, with PRR far above 2
    val pair = series(quarters, 1, 1, 1, 1)
    Trend.firstFlagged(quarters, pair, drug, reaction, total, Disproportionality.isCandidate) shouldBe
      Some("2024Q3")
    val upToThird = TwoByTwo.fromMarginals(3000L, 60L, 30L, 3L)
    upToThird.map(Disproportionality.isCandidate) shouldBe Some(true)
    TwoByTwo.fromMarginals(2000L, 40L, 20L, 2L).map(Disproportionality.isCandidate) shouldBe Some(false)
  }

  it should "return nothing for a series that never passes" in {
    val pair = series(quarters, 0, 1, 0, 0)
    Trend.firstFlagged(quarters, pair, drug, reaction, total, Disproportionality.isCandidate) shouldBe None
    Trend.firstFlagged(
      quarters,
      Map.empty,
      drug,
      reaction,
      total,
      Disproportionality.isCandidate
    ) shouldBe None
    Trend.firstFlagged(Seq.empty, pair, drug, reaction, total, Disproportionality.isCandidate) shouldBe None
  }

  it should "use the screen it is given" in {
    val pair = series(quarters, 3, 0, 0, 0)
    Trend.firstFlagged(quarters, pair, drug, reaction, total, Disproportionality.isCandidate) shouldBe
      Some("2024Q1")
    Trend.firstFlagged(quarters, pair, drug, reaction, total, _ => false) shouldBe None
  }

  behavior of "Trend.foldEarlier"

  it should "move the cases of earlier quarters into the first loaded quarter" in {
    Trend.foldEarlier("2014Q3", Map("1999Q1" -> 2L, "2014Q2" -> 3L, "2014Q3" -> 10L, "2015Q1" -> 7L)) shouldBe
      Map("2014Q3" -> 15L, "2015Q1" -> 7L)
    Trend.foldEarlier("2014Q3", Map("2010Q4" -> 4L, "2016Q1" -> 1L)) shouldBe Map(
      "2014Q3" -> 4L,
      "2016Q1" -> 1L
    )
    Trend.foldEarlier("2014Q3", Map("2015Q1" -> 7L)) shouldBe Map("2015Q1" -> 7L)
    Trend.foldEarlier("2014Q3", Map.empty) shouldBe Map.empty
  }

  it should "keep the total of every series" in {
    val cases = Map("1986Q4" -> 1L, "2009Q2" -> 5L, "2014Q3" -> 2L, "2020Q1" -> 9L)
    Trend.foldEarlier("2014Q3", cases).values.sum shouldBe cases.values.sum
  }

  behavior of "Background.of"

  it should "fold the totals and every drug's series, and list the quarters in order" in {
    val background = Background.of(
      "2014Q3",
      Seq(QuarterTotal("2015Q1", 100L), QuarterTotal("2009Q2", 5L), QuarterTotal("2014Q4", 50L)),
      Seq(
        DrugQuarterTotal("7", "2009Q2", 1L),
        DrugQuarterTotal("7", "2015Q1", 4L),
        DrugQuarterTotal("8", "2014Q4", 2L)
      )
    )
    background.quarters shouldBe Seq("2014Q3", "2014Q4", "2015Q1")
    background.total shouldBe Map("2014Q3" -> 5L, "2014Q4" -> 50L, "2015Q1" -> 100L)
    background.drugs shouldBe Map("7" -> Map("2014Q3" -> 1L, "2015Q1" -> 4L), "8" -> Map("2014Q4" -> 2L))
  }
}
