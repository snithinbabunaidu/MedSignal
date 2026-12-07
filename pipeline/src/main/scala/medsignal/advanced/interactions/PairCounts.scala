package medsignal.advanced.interactions

import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.functions.{broadcast, col, count, lit}

/** Counts of cases by drug pair, from a self-join of `clean.case_drug`. */
object PairCounts {

  /** One row per case and unordered pair of formulary drugs in it: `caseid`, `rxcuiA`, `rxcuiB`, with
    * `rxcuiA < rxcuiB`. The drugs are cut down to the formulary before the join, or the pairs of every drug
    * in FAERS would be built.
    */
  def pairs(caseDrug: Dataset[CaseDrug], formulary: Dataset[FormularyDrug]): DataFrame = {
    val listed = broadcast(formulary.select(col("rxcui")).distinct())
    val drugs = caseDrug.select(col("caseid"), col("rxcui")).join(listed, Seq("rxcui"), "left_semi")
    drugs
      .as("l")
      .join(drugs.as("r"), col("l.caseid") === col("r.caseid") && col("l.rxcui") < col("r.rxcui"))
      .select(col("l.caseid").as("caseid"), col("l.rxcui").as("rxcuiA"), col("r.rxcui").as("rxcuiB"))
  }

  /** `rxcuiA`, `rxcuiB`, `pairCases`: the cases with both drugs, for the pairs with at least `minPairCases`.
    */
  def pairSizes(pairs: DataFrame, minPairCases: Long): DataFrame =
    pairs
      .groupBy(col("rxcuiA"), col("rxcuiB"))
      .agg(count(lit(1)).as("pairCases"))
      .filter(col("pairCases") >= minPairCases)

  /** `rxcuiA`, `rxcuiB`, `term`, `a`, `pairCases` for the pairs with at least `minPairCases` cases. `a` is
    * the number of those cases that have the reaction. `case_drug` and `case_reaction` hold one row per case
    * and key, so a plain count is a count of distinct cases.
    */
  def pairReaction(pairs: DataFrame, caseReaction: Dataset[CaseReaction], minPairCases: Long): DataFrame =
    pairs
      .join(broadcast(pairSizes(pairs, minPairCases)), Seq("rxcuiA", "rxcuiB"))
      .join(caseReaction.select(col("caseid"), col("term")), Seq("caseid"))
      .groupBy(col("rxcuiA"), col("rxcuiB"), col("term"), col("pairCases"))
      .agg(count(lit(1)).as("a"))
      .select(col("rxcuiA"), col("rxcuiB"), col("term"), col("a"), col("pairCases"))
}
