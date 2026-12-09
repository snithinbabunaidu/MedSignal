package medsignal.backtest.scoring

import medsignal.backtest.asof.{Quarters, SignalHistory}
import medsignal.labeltext.labeled.LabeledStatus
import medsignal.raw.reference.warnings.FdaWarning
import medsignal.stats.{Disproportionality, TwoByTwo}
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.functions.broadcast

/** When MedSignal would first have shown each warning, and how that compares with the FDA's date. */
object BacktestScoring {

  /** A history row that passes the statistical screen on its own counts. */
  def isCandidate(h: SignalHistory): Boolean = Disproportionality.isCandidate(TwoByTwo(h.a, h.b, h.c, h.d))

  /** Quarters from `quarter` to `warningQuarter`: positive when `quarter` is the earlier one. */
  def lead(warningQuarter: String, quarter: String): Option[Int] =
    for {
      warned <- Quarters.index(warningQuarter)
      flagged <- Quarters.index(quarter)
    } yield warned - flagged

  /** The earliest row, and on a tie the one with the highest score. */
  private def first(rows: Seq[SignalHistory]): Option[SignalHistory] =
    rows.sortBy(h => (h.asOfQuarter, -h.score, h.rxcui, h.term)).headOption

  /** The result of one warning from its pairs and the history rows of those pairs. */
  def scoreOne(warning: FdaWarning, pairs: Seq[WarningPair], rows: Seq[SignalHistory]): BacktestResult = {
    val candidates = rows.filter(isCandidate)
    val flagged = first(candidates.filter(_.labeledStatus == LabeledStatus.Unlabeled))
    val noLabel = first(candidates.filter(_.labeledStatus == LabeledStatus.NoLabel))
    val warningQuarter = Quarters.of(warning.warningDate)
    val leadQuarters = flagged.flatMap(h => lead(warningQuarter, h.asOfQuarter))
    BacktestResult(
      warning.warningId,
      warning.scope,
      warning.target,
      warning.terms,
      warning.warningDate,
      warningQuarter,
      matchedDrugs = pairs.map(_.rxcui).distinct.length,
      pairsWithReports = rows.map(h => (h.rxcui, h.term)).distinct.length,
      firstFlaggedQuarter = flagged.map(_.asOfQuarter),
      flaggedRxcui = flagged.map(_.rxcui),
      flaggedTerm = flagged.map(_.term),
      leadQuarters = leadQuarters,
      flaggedBefore = leadQuarters.exists(_ >= 1),
      firstNoLabelQuarter = noLabel.map(_.asOfQuarter),
      sourceUrl = warning.sourceUrl
    )
  }

  /** One result per warning, also for a warning that matches no drug: dropping it would raise the share. */
  def scoreAll(
      warnings: Seq[FdaWarning],
      pairs: Seq[WarningPair],
      matched: Seq[(String, SignalHistory)]
  ): Seq[BacktestResult] = {
    val pairsOf = pairs.groupBy(_.warningId)
    val rowsOf = matched.groupBy(_._1).map { case (id, rows) => id -> rows.map(_._2) }
    warnings.map(w =>
      scoreOne(w, pairsOf.getOrElse(w.warningId, Seq.empty), rowsOf.getOrElse(w.warningId, Seq.empty))
    )
  }

  /** The history rows of the warnings' pairs are few, so they are brought to the driver and scored there. */
  def score(
      history: Dataset[SignalHistory],
      pairs: Dataset[WarningPair],
      warnings: Dataset[FdaWarning]
  ): Dataset[BacktestResult] = {
    import history.sparkSession.implicits._
    val matched = history
      .joinWith(broadcast(pairs), history("rxcui") === pairs("rxcui") && history("term") === pairs("term"))
      .map { case (row, pair) => (pair.warningId, row) }
      .collect()
      .toSeq
    scoreAll(warnings.collect().toSeq, pairs.collect().toSeq, matched).toDS()
  }

  /** The middle value; for an even count the mean of the two middle values. */
  def median(values: Seq[Int]): Option[Double] = {
    val sorted = values.sorted
    val n = sorted.length
    if (n == 0) None
    else if (n % 2 == 1) Some(sorted(n / 2).toDouble)
    else Some((sorted(n / 2 - 1) + sorted(n / 2)) / 2.0)
  }

  def summary(results: Seq[BacktestResult]): BacktestSummary = {
    val before = results.filter(_.flaggedBefore)
    BacktestSummary(
      warnings = results.length,
      matchable = results.count(_.pairsWithReports > 0),
      everFlagged = results.count(_.firstFlaggedQuarter.isDefined),
      flaggedBefore = before.length,
      shareFlaggedBefore = if (results.isEmpty) 0.0 else before.length.toDouble / results.length.toDouble,
      medianLeadFlaggedBefore = median(before.flatMap(_.leadQuarters)),
      medianLeadEverFlagged = median(results.flatMap(_.leadQuarters))
    )
  }
}
