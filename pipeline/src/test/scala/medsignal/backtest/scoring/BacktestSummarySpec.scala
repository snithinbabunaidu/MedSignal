package medsignal.backtest.scoring

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class BacktestSummarySpec extends AnyFlatSpec with should.Matchers {

  import BacktestFixture._

  private def result(id: String, lead: Option[Int], pairsWithReports: Int = 1): BacktestResult =
    BacktestResult(
      id,
      W3.scope,
      W3.target,
      W3.terms,
      W3.warningDate,
      "2016Q2",
      matchedDrugs = if (pairsWithReports > 0) 1 else 0,
      pairsWithReports = pairsWithReports,
      firstFlaggedQuarter = lead.map(_ => "2015Q1"),
      flaggedRxcui = lead.map(_ => Metformin),
      flaggedTerm = lead.map(_ => "LACTIC ACIDOSIS"),
      leadQuarters = lead,
      flaggedBefore = lead.exists(_ >= 1),
      firstNoLabelQuarter = None,
      sourceUrl = W3.sourceUrl
    )

  behavior of "BacktestScoring.summary"

  it should "use all warnings as the denominator of the share" in {
    val s = BacktestScoring.summary(
      Seq(
        result("a", Some(3)),
        result("b", Some(1)),
        result("c", Some(-2)),
        result("d", None, pairsWithReports = 0)
      )
    )
    (s.warnings, s.matchable, s.everFlagged, s.flaggedBefore) shouldBe ((4, 3, 3, 2))
    s.shareFlaggedBefore shouldBe 0.5
    s.medianLeadFlaggedBefore shouldBe Some(2.0)
    // the flag that came two quarters late pulls the median over every flag down
    s.medianLeadEverFlagged shouldBe Some(1.0)
  }

  it should "give zeros and no median for no warnings" in {
    BacktestScoring.summary(Seq.empty) shouldBe BacktestSummary(0, 0, 0, 0, 0.0, None, None)
  }

  behavior of "BacktestScoring.median"

  it should "give 2 for leads 1, 2 and 5" in {
    BacktestScoring.median(Seq(5, 1, 2)) shouldBe Some(2.0)
  }

  it should "give 3 for 2 and 4" in {
    BacktestScoring.median(Seq(4, 2)) shouldBe Some(3.0)
    BacktestScoring.median(Seq(1, 2)) shouldBe Some(1.5)
  }

  it should "give none for no values" in {
    BacktestScoring.median(Seq.empty) shouldBe None
  }
}
