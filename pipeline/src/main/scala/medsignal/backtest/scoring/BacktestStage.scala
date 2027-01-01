package medsignal.backtest.scoring

import medsignal.backtest.asof.{AsOfStage, SignalHistory}
import medsignal.signals.group.TermGroups
import medsignal.common.{Cadence, Delta, RunContext, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.warnings.FdaWarning
import medsignal.signals.counts.{AdverseEventStat, EventCountsStage}
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{broadcast, col}
import org.slf4j.LoggerFactory

/** Scores the known FDA warnings against `results.SignalHistory` and writes `results.BacktestResult`. An
  * evaluation job: it does nothing unless `medsignal.evaluation.enabled` is true.
  */
final class BacktestStage extends Stage {

  import BacktestStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult =
    if (!AsOfStage.evaluationEnabled) {
      log.info(s"$Name skipped (evaluation disabled)")
      StageResult(0L, 0L, 0L)
    } else {
      implicit val spark: SparkSession = ctx.spark
      import spark.implicits._
      val warnings = Delta.read[FdaWarning](Tables.raw("fda_warning"))
      val pairs = TermGroups
        .load()
        .apply(WarningMatcher.pairs(warnings, Delta.read[FormularyDrug](Tables.raw("formulary"))))
      val results = BacktestScoring.score(Delta.read[SignalHistory](AsOfStage.Path), pairs, warnings)
      Delta.overwrite(results.coalesce(1), Path)
      val rows = Delta.read[BacktestResult](Path).collect().toSeq
      log.info(s"$Name: ${summaryLine(BacktestScoring.summary(rows))}")
      rows.sortBy(_.warningDate.getTime).foreach(r => log.info(s"$Name: ${resultLine(r)}"))
      StageResult(warnings.count(), rows.length.toLong, 0L)
    }
}

object BacktestStage {

  val Name: String = "backtest.scoring"

  def Path: String = Tables.results("BacktestResult")

  private val log = LoggerFactory.getLogger(classOf[BacktestStage])

  private def shown(x: Option[Double]): String = x.map(v => f"$v%.1f").getOrElse("none")

  def summaryLine(s: BacktestSummary): String =
    f"${s.warnings} warnings, ${s.matchable} with a matched pair in the history, ${s.everFlagged} ever flagged, " +
      f"${s.flaggedBefore} flagged before the FDA (${100.0 * s.shareFlaggedBefore}%.1f%%); median lead " +
      s"${shown(s.medianLeadFlaggedBefore)} quarters over those, ${shown(s.medianLeadEverFlagged)} over every flag"

  def resultLine(r: BacktestResult): String =
    s"${r.warningId}: warned ${r.warningQuarter}, drugs ${r.matchedDrugs}, pairs in history " +
      s"${r.pairsWithReports}, first unlabeled flag ${r.firstFlaggedQuarter.getOrElse("none")}, lead " +
      s"${r.leadQuarters.map(_.toString).getOrElse("none")}, first flag without a label " +
      s"${r.firstNoLabelQuarter.getOrElse("none")}"

  /** `sbt "pipeline/runMain medsignal.backtest.scoring.BacktestStage"` prints what `docs/results/V2.md`
    * reports about the stored table.
    */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal backtest.scoring measurements")
    try {
      import spark.implicits._
      val rows = Delta.read[BacktestResult](Path).collect().toSeq.sortBy(_.warningDate.getTime)
      val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
      val names = formulary.collect().map(f => f.rxcui -> f.ingredient).toMap
      val warnings = Delta.read[FdaWarning](Tables.raw("fda_warning"))
      val groups = TermGroups.load()
      val pairs = groups.apply(WarningMatcher.pairs(warnings, formulary))
      // pairs with any report at all, whether or not they ever passed the screen
      val reported = Delta
        .read[AdverseEventStat](EventCountsStage.StatsPath)
        .join(broadcast(pairs), Seq("rxcui", "term"))
        .select(col("warningId"), col("term"))
        .distinct()
        .as[(String, String)]
        .collect()
        .toSeq
      val everLabelled = Delta
        .read[SignalHistory](AsOfStage.Path)
        .join(broadcast(pairs), Seq("rxcui", "term"))
        .filter(col("labeledStatus") =!= "no_label")
        .select(col("warningId"))
        .distinct()
        .as[String]
        .collect()
        .toSet
      def reason(r: BacktestResult): String =
        if (r.firstFlaggedQuarter.isDefined) ""
        else if (r.matchedDrugs == 0) "no matching drug"
        else if (!reported.exists(_._1 == r.warningId)) "term never reported"
        else if (r.pairsWithReports == 0) "never passed the screen"
        else if (r.firstNoLabelQuarter.isDefined && !everLabelled(r.warningId)) "no label to compare with"
        else "already labeled when first a candidate"
      val noLabelLeads =
        rows.flatMap(r => r.firstNoLabelQuarter.flatMap(BacktestScoring.lead(r.warningQuarter, _)))
      val s = BacktestScoring.summary(rows)
      val lines = Seq(
        summaryLine(s),
        s"flagged at least two quarters before (one quarter charged for publication): " +
          s"${rows.count(_.leadQuarters.exists(_ >= 2))} of ${rows.length}",
        s"by the counts alone (first candidate with no label): ${noLabelLeads.length} warnings have such a " +
          s"quarter; ${noLabelLeads.count(_ >= 1)} of ${rows.length} at least one quarter before, " +
          s"${noLabelLeads.count(_ >= 2)} at least two; median lead ${shown(BacktestScoring.median(noLabelLeads))}",
        "",
        "| Warning | Scope and target | Warned | Drugs | Pairs in history | First unlabeled flag | Lead | Flagged by | " +
          "First candidate without a label | Lead by counts | Not flagged because |",
        "|---|---|---|---|---|---|---|---|---|---|---|"
      ) ++ rows.map { r =>
        val by =
          r.flaggedRxcui.map(x => s"${names.getOrElse(x, x)}, ${r.flaggedTerm.getOrElse("")}").getOrElse("")
        val byCounts = r.firstNoLabelQuarter.flatMap(BacktestScoring.lead(r.warningQuarter, _))
        s"| ${r.warningId} | ${r.scope}: ${names.getOrElse(r.target, r.target)} | ${r.warningQuarter} | " +
          s"${r.matchedDrugs} | ${r.pairsWithReports} | ${r.firstFlaggedQuarter.getOrElse("")} | " +
          s"${r.leadQuarters.map(_.toString).getOrElse("")} | $by | ${r.firstNoLabelQuarter.getOrElse("")} | " +
          s"${byCounts.map(_.toString).getOrElse("")} | ${reason(r)} |"
      } ++ Seq("", "terms of the answer key with no report for any target drug:") ++
        rows.flatMap { r =>
          val seen = reported.filter(_._1 == r.warningId).map(_._2).toSet
          r.terms
            .map(t => groups.of(WarningMatcher.normal(t)))
            .distinct
            .filterNot(seen)
            .map(t => s"  ${r.warningId}: $t")
        }
      println(lines.mkString("\n"))
    } finally spark.stop()
  }
}
