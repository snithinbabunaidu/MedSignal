package medsignal.signals.counts

import medsignal.clean.casedetail.{CaseDrug, CaseOutcome, CaseReaction, LargeJoins}
import medsignal.clean.caseprofile.{CaseProfile, CaseProfileStage}
import medsignal.clean.cases.Case
import medsignal.signals.group.TermGroups
import medsignal.common.{Cadence, Delta, RunContext, Settings, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{broadcast, col}
import org.slf4j.LoggerFactory

/** Builds results `AdverseEventStat` and the three background totals, in full, from the clean case tables.
  *
  * A case whose report lists `medsignal.signals.setAside.minDrugs` drugs or more is left out of all four, and
  * counted in `SetAside` and `SetAsideTotal` instead. Without `clean.case_profile` no case is left out.
  *
  * After writing, the totals are checked against the clean tables; the stage fails when they do not agree.
  * The joins move tens of millions of rows, so the stage runs with the shuffle settings of `LargeJoins`.
  */
final class EventCountsStage extends Stage {

  import EventCountsStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = LargeJoins(ctx.spark)(build(ctx.spark))

  private def build(implicit spark: SparkSession): StageResult = {
    import spark.implicits._

    val minDrugs = Settings.config.getLong("medsignal.signals.setAside.minDrugs")
    val aside = Delta
      .readOrEmpty[CaseProfile](CaseProfileStage.Path)
      .filter(col("drugs") >= minDrugs)
      .select(col("caseid"))
      .as[Long]
      .localCheckpoint()
    val all = Delta.read[Case](Tables.clean("case"))
    val allDrugs = Delta.read[CaseDrug](Tables.clean("case_drug"))
    val cases = all.join(broadcast(aside.toDF("caseid")), Seq("caseid"), "left_anti").as[Case]
    val drugs = allDrugs.join(broadcast(aside.toDF("caseid")), Seq("caseid"), "left_anti").as[CaseDrug]
    // terms that name one problem are counted as one, so a case counts once for it
    val reactions = TermGroups.load().apply(Delta.read[CaseReaction](Tables.clean("case_reaction")))
    val outcomes = Delta.read[CaseOutcome](Tables.clean("case_outcome"))
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))

    Delta.overwrite(EventCounts.eventStats(cases, drugs, reactions, outcomes, formulary), StatsPath)
    // the totals are small tables: a few files each
    Delta.overwrite(EventCounts.drugTotals(cases, drugs).coalesce(1), DrugTotalsPath)
    Delta.overwrite(EventCounts.reactionTotals(cases, reactions).coalesce(4), ReactionTotalsPath)
    Delta.overwrite(EventCounts.quarterTotals(cases).coalesce(1), QuarterTotalsPath)

    Delta.overwrite(SetAside.pairs(aside, allDrugs, reactions, formulary).coalesce(1), SetAsidePath)
    val total = SetAsideTotal(SetAside.ManyDrugs, all.count() - cases.count())
    Delta.overwrite(Seq(total).toDS().coalesce(1), SetAsideTotalPath)

    val stats = Delta.read[AdverseEventStat](StatsPath)
    val check = EventCounts.reconcile(
      cases,
      drugs,
      reactions,
      stats,
      Delta.read[DrugQuarterTotal](DrugTotalsPath),
      Delta.read[ReactionQuarterTotal](ReactionTotalsPath),
      Delta.read[QuarterTotal](QuarterTotalsPath)
    )
    if (check.problems.nonEmpty)
      throw new IllegalStateException(s"$Name: the counts do not reconcile: ${check.problems.mkString("; ")}")

    val rowsOut = stats.count()
    log.info(s"$Name: ${total.cases} cases set aside for listing $minDrugs drugs or more")
    log.info(s"$Name: ${check.casesInClean} cases, $rowsOut AdverseEventStat rows; totals reconcile: $check")
    StageResult(check.casesInClean, rowsOut, 0L)
  }
}

object EventCountsStage {

  val Name: String = "signals.counts"

  def StatsPath: String = Tables.results("AdverseEventStat")
  def DrugTotalsPath: String = Tables.results("DrugQuarterTotal")
  def ReactionTotalsPath: String = Tables.results("ReactionQuarterTotal")
  def QuarterTotalsPath: String = Tables.results("QuarterTotal")
  def SetAsidePath: String = Tables.results("SetAside")
  def SetAsideTotalPath: String = Tables.results("SetAsideTotal")

  private val log = LoggerFactory.getLogger(classOf[EventCountsStage])

  /** `sbt "pipeline/runMain medsignal.signals.counts.EventCountsStage"` prints what `docs/results/G1.md`
    * reports about the stored tables.
    */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal signals.counts measurements")
    try {
      import spark.implicits._
      val lines = LargeJoins(spark) {
        val cases = Delta.read[Case](Tables.clean("case"))
        val drugs = Delta.read[CaseDrug](Tables.clean("case_drug"))
        val outcomes = Delta.read[CaseOutcome](Tables.clean("case_outcome"))
        val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
        val stats = Delta.read[AdverseEventStat](StatsPath)
        val quarterTotals = Delta.read[QuarterTotal](QuarterTotalsPath)
        val firstLoaded = Settings.string("medsignal.faers.firstQuarter", "2014Q3")
        val early = quarterTotals.collect().filter(_.quarter < firstLoaded)
        val total = cases.count()
        val serious = outcomes.select(col("caseid")).distinct().count()
        val onFormulary = drugs
          .join(broadcast(formulary.select(col("rxcui")).distinct()), "rxcui")
          .select(col("caseid"))
          .distinct()
          .count()
        Seq(
          s"AdverseEventStat rows: ${stats.count()}",
          s"  distinct formulary drugs in it: ${stats.select(col("rxcui")).distinct().count()}",
          s"  distinct terms in it: ${stats.select(col("term")).distinct().count()}",
          s"DrugQuarterTotal rows: ${Delta.read[DrugQuarterTotal](DrugTotalsPath).count()}",
          s"ReactionQuarterTotal rows: ${Delta.read[ReactionQuarterTotal](ReactionTotalsPath).count()}",
          s"QuarterTotal rows (quarters): ${quarterTotals.count()}",
          s"  first and last quarter: ${quarterTotals.map(_.quarter).collect().sorted.headOption.getOrElse("")} " +
            s"to ${quarterTotals.map(_.quarter).collect().sorted.lastOption.getOrElse("")}",
          s"quarters before $firstLoaded: ${early.length}, holding ${early.map(_.cases).sum} cases",
          s"total cases: $total",
          s"cases with at least one suspect formulary drug: $onFormulary",
          f"cases with a serious outcome: $serious (${serious * 100.0 / total.max(1L)}%.2f%%)"
        )
      }
      println(lines.mkString("\n"))
    } finally spark.stop()
  }
}
