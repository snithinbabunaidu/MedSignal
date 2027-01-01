package medsignal.quality

import java.sql.Timestamp

import medsignal.common.{Settings, SparkTestSession}
import medsignal.quality.Fixtures.at
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class AiChecksSpec extends AnyFlatSpec with should.Matchers with SparkTestSession with EitherValues {

  import spark.implicits._

  private val run = CheckRun("run-2", at)
  private val limits =
    AiLimits(maxQuotesMissingShare = 0.02, maxFailedSections = 0, scoreTolerance = 0.0)

  private def reads(rows: (String, Int, Int)*) =
    Some(rows.toDF("status", "claims", "quotesMissing"))

  private def score(model: String, prompt: Int, precision: Double, recall: Double, day: Int) =
    AiScoreRow(
      model,
      prompt,
      "fresh_labels",
      precision,
      recall,
      Timestamp.valueOf(s"2026-12-0$day 10:00:00")
    )

  private def statuses(results: Seq[CheckResult]) = results.map(r => r.target -> r.status)

  behavior of "Checks.ai"

  it should "read the shipped limits" in {
    QualitySettings.fromConfig(Settings.config).value.ai shouldBe limits
  }

  it should "be skipped when the second reader has written nothing" in {
    Checks.ai(run, None, None, limits).map(_.status) shouldBe Seq.fill(2)(CheckResult.Skipped)
  }

  it should "pass when quotes are in the label and no section failed" in {
    val results = Checks.ai(run, reads(("read", 100, 2), ("unread", 0, 0)), None, limits)
    statuses(results).take(2) shouldBe Seq(
      "ai_section_read.quotes_missing" -> CheckResult.Pass,
      "ai_section_read.failed" -> CheckResult.Pass
    )
  }

  it should "warn, not fail, on invented quotes and failed sections" in {
    val results = Checks.ai(run, reads(("read", 100, 3), ("failed", 0, 0)), None, limits).take(2)
    results.map(_.status) shouldBe Seq.fill(2)(CheckResult.Warn)
    results.exists(_.failed) shouldBe false
    results.head.message should include("3 of 100 claims")
    results(1).observed shouldBe Some(1.0)
  }

  it should "skip the quote share when there is no claim" in {
    statuses(Checks.ai(run, reads(("unread", 0, 0)), None, limits)) should contain(
      "ai_section_read.quotes_missing" -> CheckResult.Skipped
    )
  }

  it should "warn when the newest score is below that of the model before" in {
    val results = Checks.aiScoresOf(
      run,
      Seq(score("new", 1, 0.90, 0.97, day = 3), score("old", 1, 0.97, 0.95, day = 1)),
      limits
    )
    statuses(results) shouldBe Seq(
      "ai_score.fresh_labels.precision" -> CheckResult.Warn,
      "ai_score.fresh_labels.recall" -> CheckResult.Pass
    )
    results.head.message should include("old prompt 1 had 0.97")
  }

  it should "compare with the prompt before, and have nothing to compare a first score with" in {
    val twoPrompts = Seq(score("a", 2, 0.9, 0.9, day = 2), score("a", 1, 0.9, 0.9, day = 1))
    Checks.aiScoresOf(run, twoPrompts, limits).map(_.status) shouldBe Seq.fill(2)(CheckResult.Pass)
    Checks.aiScoresOf(run, twoPrompts.take(1), limits).map(_.status) shouldBe
      Seq.fill(2)(CheckResult.Skipped)
  }
}
