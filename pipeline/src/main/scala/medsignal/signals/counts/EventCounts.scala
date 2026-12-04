package medsignal.signals.counts

import medsignal.clean.casedetail.{CaseDrug, CaseOutcome, CaseReaction}
import medsignal.clean.cases.Case
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{broadcast, coalesce, col, count, countDistinct, lit, max, sum, when}

/** What the totals were checked against, and what was found.
  *
  * @param drugsOutOfStep
  *   drugs whose summed `DrugQuarterTotal` differs from their distinct cases in `case_drug`
  * @param cellsOutOfOrder
  *   `AdverseEventStat` rows that break `cases <= drug total`, `seriousCases <= cases` or `deathCases <=
  *   seriousCases`
  */
final case class Reconciliation(
    casesInClean: Long,
    quarterTotalSum: Long,
    reactionRows: Long,
    reactionTotalSum: Long,
    drugsOutOfStep: Long,
    cellsOutOfOrder: Long
) {

  /** Empty when every check holds. */
  def problems: List[String] = List(
    Option.when(quarterTotalSum != casesInClean)(
      s"QuarterTotal sums to $quarterTotalSum cases but clean.case has $casesInClean"
    ),
    Option.when(reactionTotalSum != reactionRows)(
      s"ReactionQuarterTotal sums to $reactionTotalSum but case_reaction has $reactionRows rows of cases in clean.case"
    ),
    Option.when(drugsOutOfStep != 0L)(
      s"$drugsOutOfStep drugs whose DrugQuarterTotal sum differs from their distinct cases in case_drug"
    ),
    Option.when(cellsOutOfOrder != 0L)(
      s"$cellsOutOfOrder AdverseEventStat rows break cases <= drug total, serious <= cases or death <= serious"
    )
  ).flatten
}

/** Counts of distinct cases, as transforms without side effects.
  *
  * A count of rows here is a count of distinct cases only because `case_drug` is unique on (`caseid`,
  * `rxcui`) and `case_reaction` on (`caseid`, `term`), and a case has exactly one quarter. No join in this
  * object may multiply rows.
  */
object EventCounts {

  val Death: String = "DE"

  /** `caseid` and `quarter` of every case. */
  private def quarters(cases: Dataset[Case]): DataFrame = cases.select(col("caseid"), col("quarter"))

  /** One row per case that has an outcome: `caseid`, `serious` (always 1: every outcome code that S3 keeps is
    * a serious one) and `death` (1 when one of its outcomes is `DE`).
    */
  def caseFlags(outcomes: Dataset[CaseOutcome]): DataFrame =
    outcomes
      .groupBy(col("caseid"))
      .agg(max(lit(1)).as("serious"), max(when(col("outcome") === Death, 1).otherwise(0)).as("death"))

  /** Cases per formulary drug, reaction and quarter, with serious and death counts and a running total. */
  def eventStats(
      cases: Dataset[Case],
      drugs: Dataset[CaseDrug],
      reactions: Dataset[CaseReaction],
      outcomes: Dataset[CaseOutcome],
      formulary: Dataset[FormularyDrug]
  ): Dataset[AdverseEventStat] = {
    import cases.sparkSession.implicits._
    val onFormulary = broadcast(formulary.select(col("rxcui")).distinct())
    val upToThisQuarter = Window
      .partitionBy(col("rxcui"), col("term"))
      .orderBy(col("quarter"))
      .rowsBetween(Window.unboundedPreceding, Window.currentRow)

    drugs
      .select(col("caseid"), col("rxcui"))
      .join(onFormulary, "rxcui") // formulary drugs only, before the large join
      .join(reactions.toDF(), "caseid")
      .join(quarters(cases), "caseid")
      .join(caseFlags(outcomes), Seq("caseid"), "left")
      .groupBy(col("rxcui"), col("term"), col("quarter"))
      .agg(
        count(lit(1)).as("cases"),
        sum(coalesce(col("serious"), lit(0))).as("seriousCases"),
        sum(coalesce(col("death"), lit(0))).as("deathCases")
      )
      .withColumn("cumulativeCases", sum(col("cases")).over(upToThisQuarter))
      .as[AdverseEventStat]
  }

  /** Cases per drug and quarter, for every resolved drug, on the formulary or not. */
  def drugTotals(cases: Dataset[Case], drugs: Dataset[CaseDrug]): Dataset[DrugQuarterTotal] = {
    import cases.sparkSession.implicits._
    drugs
      .select(col("caseid"), col("rxcui"))
      .join(quarters(cases), "caseid")
      .groupBy(col("rxcui"), col("quarter"))
      .agg(count(lit(1)).as("cases"))
      .as[DrugQuarterTotal]
  }

  /** Cases per reaction term and quarter, whatever the drugs. */
  def reactionTotals(
      cases: Dataset[Case],
      reactions: Dataset[CaseReaction]
  ): Dataset[ReactionQuarterTotal] = {
    import cases.sparkSession.implicits._
    reactions
      .toDF()
      .join(quarters(cases), "caseid")
      .groupBy(col("term"), col("quarter"))
      .agg(count(lit(1)).as("cases"))
      .as[ReactionQuarterTotal]
  }

  /** Cases per quarter. */
  def quarterTotals(cases: Dataset[Case]): Dataset[QuarterTotal] = {
    import cases.sparkSession.implicits._
    cases.groupBy(col("quarter")).agg(count(lit(1)).as("cases")).as[QuarterTotal]
  }

  /** Checks the four tables against the clean tables they were built from. */
  def reconcile(
      cases: Dataset[Case],
      drugs: Dataset[CaseDrug],
      reactions: Dataset[CaseReaction],
      stats: Dataset[AdverseEventStat],
      drugTotals: Dataset[DrugQuarterTotal],
      reactionTotals: Dataset[ReactionQuarterTotal],
      quarterTotals: Dataset[QuarterTotal]
  ): Reconciliation = {
    def summed(table: DataFrame): Long = table.agg(coalesce(sum(col("cases")), lit(0L))).head().getLong(0)

    val perDrugTotal = drugTotals.groupBy(col("rxcui")).agg(sum(col("cases")).as("total"))
    val perDrugCases = drugs.groupBy(col("rxcui")).agg(countDistinct(col("caseid")).as("distinctCases"))
    val drugsOutOfStep = perDrugTotal
      .join(perDrugCases, Seq("rxcui"), "full_outer")
      .where(!(col("total") <=> col("distinctCases")))
      .count()

    val cellsOutOfOrder = stats
      .toDF()
      .join(drugTotals.toDF().withColumnRenamed("cases", "drugCases"), Seq("rxcui", "quarter"), "left")
      .where(
        col("drugCases").isNull || col("cases") > col("drugCases") ||
          col("seriousCases") > col("cases") || col("deathCases") > col("seriousCases")
      )
      .count()

    Reconciliation(
      casesInClean = cases.count(),
      quarterTotalSum = summed(quarterTotals.toDF()),
      reactionRows = reactions.toDF().join(cases.select(col("caseid")), Seq("caseid"), "left_semi").count(),
      reactionTotalSum = summed(reactionTotals.toDF()),
      drugsOutOfStep = drugsOutOfStep,
      cellsOutOfOrder = cellsOutOfOrder
    )
  }
}
