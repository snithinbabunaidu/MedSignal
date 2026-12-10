package medsignal.backtest.scoring

import java.sql.Date

/** One known FDA warning against the signal history. Row of `results.BacktestResult`, unique on `warningId`.
  *
  * @param warningQuarter
  *   the quarter that contains `warningDate`
  * @param matchedDrugs
  *   formulary drugs the target resolved to
  * @param pairsWithReports
  *   matched drug and reaction pairs that appear in the signal history in any quarter
  * @param firstFlaggedQuarter
  *   the first quarter in which a matched pair was an unlabeled candidate
  * @param flaggedRxcui
  *   the pair that flagged first; the highest score on a tie
  * @param leadQuarters
  *   quarters from the first flag to the warning; negative when the flag came after
  * @param flaggedBefore
  *   the flag came at least one quarter before the warning
  * @param firstNoLabelQuarter
  *   the first quarter in which a matched pair was a candidate with no label to compare it with; reported,
  *   not counted as a flag
  */
final case class BacktestResult(
    warningId: String,
    scope: String,
    target: String,
    terms: Seq[String],
    warningDate: Date,
    warningQuarter: String,
    matchedDrugs: Int,
    pairsWithReports: Int,
    firstFlaggedQuarter: Option[String],
    flaggedRxcui: Option[String],
    flaggedTerm: Option[String],
    leadQuarters: Option[Int],
    flaggedBefore: Boolean,
    firstNoLabelQuarter: Option[String],
    sourceUrl: String
)

/** The backtest in a few numbers.
  *
  * @param matchable
  *   warnings with a matched pair in the history
  * @param shareFlaggedBefore
  *   `flaggedBefore` over all warnings, those that could not be matched included
  * @param medianLeadFlaggedBefore
  *   median lead over the warnings flagged before the FDA
  * @param medianLeadEverFlagged
  *   median lead over every flagged warning; can be negative
  */
final case class BacktestSummary(
    warnings: Int,
    matchable: Int,
    everFlagged: Int,
    flaggedBefore: Int,
    shareFlaggedBefore: Double,
    medianLeadFlaggedBefore: Option[Double],
    medianLeadEverFlagged: Option[Double]
)

/** A drug and reaction that a warning is about. */
final case class WarningPair(warningId: String, rxcui: String, term: String)
