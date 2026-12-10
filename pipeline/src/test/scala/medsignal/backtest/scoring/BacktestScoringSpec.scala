package medsignal.backtest.scoring

import com.typesafe.config.ConfigFactory
import medsignal.backtest.asof.AsOfStage
import medsignal.common.{Cadence, Delta, SparkTestSession, StageResult, Tables}
import medsignal.run.StageRegistry
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class BacktestScoringSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import BacktestFixture._
  import spark.implicits._

  private lazy val results: Map[String, BacktestResult] =
    BacktestScoring
      .score(History.toDS(), WarningMatcher.pairs(Warnings.toDS(), Formulary.toDS()), Warnings.toDS())
      .collect()
      .map(r => r.warningId -> r)
      .toMap

  /** One warning on one pair, with the rows given. */
  private def scored(rows: medsignal.backtest.asof.SignalHistory*): BacktestResult =
    BacktestScoring.scoreOne(W3, WarningMatcher.pairsOf(Seq(W3), Formulary), rows)

  private def lactic(quarter: String, status: String, a: Long = 10L) =
    row(Metformin, "LACTIC ACIDOSIS", quarter, status, a)

  behavior of "BacktestScoring"

  it should "take the earliest unlabeled candidate as the first flagged quarter" in {
    val w1 = results("W1")
    (w1.warningQuarter, w1.firstFlaggedQuarter, w1.leadQuarters, w1.flaggedBefore) shouldBe
      (("2015Q2", Some("2014Q4"), Some(2), true))
    // two pairs flag in 2014Q4; the one with the higher score is named
    (w1.flaggedRxcui, w1.flaggedTerm) shouldBe ((Some(Empa), Some("KETOACIDOSIS")))
    (w1.matchedDrugs, w1.pairsWithReports) shouldBe ((3, 3))
  }

  it should "not flag on a labeled row" in {
    val w3 = results("W3")
    (w3.firstFlaggedQuarter, w3.leadQuarters, w3.flaggedBefore, w3.firstNoLabelQuarter) shouldBe
      ((None, None, false, None))
    (w3.matchedDrugs, w3.pairsWithReports) shouldBe ((1, 1))
  }

  it should "not flag on a row that fails the screen" in {
    // W1 has an unlabeled row in 2014Q3 with two cases; it does not count
    results("W1").firstFlaggedQuarter shouldBe Some("2014Q4")
    scored(lactic("2015Q1", Unlabeled, a = 2L)).firstFlaggedQuarter shouldBe None
  }

  it should "not count a flag in the quarter of the warning as before" in {
    val w2 = results("W2")
    (w2.warningQuarter, w2.firstFlaggedQuarter, w2.leadQuarters, w2.flaggedBefore) shouldBe
      (("2017Q2", Some("2017Q2"), Some(0), false))
    w2.flaggedTerm shouldBe Some("CALCIPHYLAXIS")
  }

  it should "give a negative lead to a flag after the warning" in {
    val late = scored(lactic("2016Q4", Unlabeled))
    (late.warningQuarter, late.leadQuarters, late.flaggedBefore) shouldBe (("2016Q2", Some(-2), false))
  }

  it should "give no quarter to a warning that is never flagged" in {
    val never = scored()
    (never.firstFlaggedQuarter, never.leadQuarters, never.flaggedBefore, never.pairsWithReports) shouldBe
      ((None, None, false, 0))
  }

  it should "keep an unmatched warning, with no drugs" in {
    val w4 = results("W4")
    (w4.matchedDrugs, w4.pairsWithReports, w4.firstFlaggedQuarter, w4.flaggedBefore) shouldBe ((
      0,
      0,
      None,
      false
    ))
    results.keySet shouldBe Set("W1", "W2", "W3", "W4")
  }

  it should "record the first candidate without a label separately" in {
    // dapagliflozin is a candidate with no label in 2014Q3, a quarter before the first unlabeled flag
    results("W1").firstNoLabelQuarter shouldBe Some("2014Q3")
    val onlyNoLabel = scored(lactic("2015Q1", NoLabel), lactic("2015Q2", NoLabel))
    (onlyNoLabel.firstNoLabelQuarter, onlyNoLabel.firstFlaggedQuarter, onlyNoLabel.flaggedBefore) shouldBe
      ((Some("2015Q1"), None, false))
  }

  it should "count quarters between two quarter names" in {
    BacktestScoring.lead("2015Q2", "2014Q4") shouldBe Some(2)
    BacktestScoring.lead("2015Q2", "2015Q3") shouldBe Some(-1)
    BacktestScoring.lead("2015Q2", "soon") shouldBe None
  }

  behavior of "BacktestStage"

  private def seed(): Unit = {
    Delta.overwrite(History.toDS(), AsOfStage.Path)
    Delta.overwrite(Warnings.toDS(), Tables.raw("fda_warning"))
    Delta.overwrite(Formulary.toDS(), Tables.raw("formulary"))
  }

  it should "do nothing when evaluation is disabled" in {
    seed()
    (new BacktestStage).run(testContext()) shouldBe StageResult(0L, 0L, 0L)
    Delta.exists(BacktestStage.Path) shouldBe false
  }

  it should "write one row per warning" in {
    seed()
    System.setProperty("medsignal.evaluation.enabled", "true")
    ConfigFactory.invalidateCaches()
    try
      (new BacktestStage)
        .run(testContext()) shouldBe StageResult(rowsIn = 4L, rowsOut = 4L, rowsRejected = 0L)
    finally {
      System.clearProperty("medsignal.evaluation.enabled")
      ConfigFactory.invalidateCaches()
    }
    Delta.read[BacktestResult](BacktestStage.Path).collect().map(r => r.warningId -> r).toMap shouldBe results
  }

  it should "be registered for the full cadence, after the history" in {
    val registered = StageRegistry.load().map(_.find(_.stage.name == "backtest.scoring"))
    registered.map(_.map(_.stage.cadences)) shouldBe Right(Some(Set[Cadence](Cadence.Full)))
    registered.map(_.exists(_.after.contains("backtest.asof"))) shouldBe Right(true)
  }
}
