package medsignal.advanced.exposure

import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.clean.cases.Case
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.functions.{broadcast, col, countDistinct, substring}

/** A drug and a reaction: the key of a signal. */
final case class DrugTerm(rxcui: String, term: String)

/** Reports per 100,000 Part D claims, for a drug and for a signal.
  *
  * A case belongs to the year of the quarter it was first received (`Case.quarter`). A row is written only
  * where the drug has Part D claims in that year and at least one case: a FAERS year with no Part D file has
  * no row, and neither has a drug Part D does not list.
  */
object ExposureRates {

  val Per: Double = 100000.0

  /** `reports * 100000 / totalClaims`, or nothing when the claims are below `minClaims`: a rate over a
    * handful of claims says nothing.
    */
  def rate(reports: Long, totalClaims: Long, minClaims: Long): Option[Double] =
    if (totalClaims > 0L && totalClaims >= minClaims) Some(reports * Per / totalClaims) else None

  /** Distinct cases of each drug per year, beside its claims. */
  def byDrug(
      cases: Dataset[Case],
      caseDrug: Dataset[CaseDrug],
      claims: Dataset[DrugYearClaims],
      minClaims: Long
  ): Dataset[Exposure] = {
    import cases.sparkSession.implicits._
    drugCases(caseDrug, claims)
      .join(caseYears(cases, claims), Seq("caseid"))
      .groupBy(col("rxcui"), col("year"))
      .agg(countDistinct(col("caseid")).as("reports"))
      .join(broadcast(claims.toDF()), Seq("rxcui", "year"))
      .select(col("rxcui"), col("year"), col("totalClaims"), col("reports"))
      .as[(String, Int, Long, Long)]
      .map { case (rxcui, year, totalClaims, reports) =>
        Exposure(rxcui, year, totalClaims, rate(reports, totalClaims, minClaims))
      }
  }

  /** The same for the pairs in `signals`: distinct cases that have both the drug and the reaction. A case of
    * the drug with another reaction is not counted, and a pair that is not a signal has no row.
    */
  def bySignal(
      cases: Dataset[Case],
      caseDrug: Dataset[CaseDrug],
      caseReaction: Dataset[CaseReaction],
      signals: Dataset[DrugTerm],
      claims: Dataset[DrugYearClaims],
      minClaims: Long
  ): Dataset[SignalExposure] = {
    import cases.sparkSession.implicits._
    val pairs = signals.distinct().toDF()
    val drugs = drugCases(caseDrug, claims)
      .join(broadcast(pairs.select(col("rxcui")).distinct()), Seq("rxcui"), "left_semi")
    val reactions = caseReaction
      .select(col("caseid"), col("term"))
      .join(broadcast(pairs.select(col("term")).distinct()), Seq("term"), "left_semi")
    drugs
      .join(caseYears(cases, claims), Seq("caseid"))
      .join(reactions, Seq("caseid"))
      .join(broadcast(pairs), Seq("rxcui", "term"), "left_semi")
      .groupBy(col("rxcui"), col("term"), col("year"))
      .agg(countDistinct(col("caseid")).as("reports"))
      .join(broadcast(claims.toDF()), Seq("rxcui", "year"))
      .select(col("rxcui"), col("term"), col("year"), col("totalClaims"), col("reports"))
      .as[(String, String, Int, Long, Long)]
      .map { case (rxcui, term, year, totalClaims, reports) =>
        SignalExposure(rxcui, term, year, rate(reports, totalClaims, minClaims))
      }
  }

  /** `caseid` and year of the cases received in a year that has Part D claims. */
  private def caseYears(cases: Dataset[Case], claims: Dataset[DrugYearClaims]): DataFrame =
    cases
      .select(col("caseid"), substring(col("quarter"), 1, 4).cast("int").as("year"))
      .join(broadcast(claims.select(col("year")).distinct()), Seq("year"), "left_semi")

  /** `caseid` and `rxcui` of the suspect drugs that have Part D claims in any year. */
  private def drugCases(caseDrug: Dataset[CaseDrug], claims: Dataset[DrugYearClaims]): DataFrame =
    caseDrug
      .select(col("caseid"), col("rxcui"))
      .join(broadcast(claims.select(col("rxcui")).distinct()), Seq("rxcui"), "left_semi")
}
