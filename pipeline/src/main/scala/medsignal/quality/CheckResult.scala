package medsignal.quality

import java.sql.Timestamp

/** One check on one target in one run. Row of `check_result`.
  *
  * @param check
  *   `schema`, `row_count`, `rejects`, `freshness`, `keys`, `extraction` or `ai_reader`
  * @param target
  *   what was checked: a table such as `clean.case`, a stage such as `raw.faers`, or a measure such as
  *   `extraction_score.recall`. One run has at most one row per check and target
  * @param status
  *   `pass`, `fail`, `warn` or `skipped`; only `fail` stops the run
  * @param observed
  *   the measured number, when there is one
  * @param threshold
  *   the limit it was compared with, when there is one
  */
final case class CheckResult(
    runId: String,
    check: String,
    target: String,
    status: String,
    observed: Option[Double],
    threshold: Option[Double],
    message: String,
    checkedAt: Timestamp
) {

  def failed: Boolean = status == CheckResult.Fail

  def skipped: Boolean = status == CheckResult.Skipped

  def warned: Boolean = status == CheckResult.Warn

  /** The line shown when the check fails, for example `keys clean.case: 3 duplicated keys (allowed 0)`. */
  def line: String = s"$check $target: $message"
}

object CheckResult {
  val Pass: String = "pass"
  val Fail: String = "fail"
  val Warn: String = "warn"
  val Skipped: String = "skipped"
}

/** The run and the moment its results are stamped with. Builds the result rows, so that a check only states
  * what it found.
  */
final case class CheckRun(runId: String, checkedAt: Timestamp) {

  def pass(
      check: String,
      target: String,
      observed: Option[Double],
      threshold: Option[Double],
      message: String
  ): CheckResult =
    CheckResult(runId, check, target, CheckResult.Pass, observed, threshold, message, checkedAt)

  def fail(
      check: String,
      target: String,
      observed: Option[Double],
      threshold: Option[Double],
      message: String
  ): CheckResult =
    CheckResult(runId, check, target, CheckResult.Fail, observed, threshold, message, checkedAt)

  /** Worth a look, and no reason to stop the run. */
  def warn(
      check: String,
      target: String,
      observed: Option[Double],
      threshold: Option[Double],
      message: String
  ): CheckResult =
    CheckResult(runId, check, target, CheckResult.Warn, observed, threshold, message, checkedAt)

  /** `pass` when `ok`, otherwise `fail`. */
  def judged(
      check: String,
      target: String,
      ok: Boolean,
      observed: Double,
      threshold: Double,
      message: String
  ): CheckResult =
    if (ok) pass(check, target, Some(observed), Some(threshold), message)
    else fail(check, target, Some(observed), Some(threshold), message)

  /** The check could not run because its input is not there yet. Never a failure. */
  def skipped(check: String, target: String, message: String): CheckResult =
    CheckResult(runId, check, target, CheckResult.Skipped, None, None, message, checkedAt)
}
