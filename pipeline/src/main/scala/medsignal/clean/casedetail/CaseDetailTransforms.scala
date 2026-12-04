package medsignal.clean.casedetail

import medsignal.clean.cases.Case
import medsignal.common.Reject
import medsignal.identity.{DrugIdentity, DrugXref}
import medsignal.raw.faers.{FaersDrug, FaersIndi, FaersOutc, FaersReac}
import org.apache.spark.sql.{Column, DataFrame, Dataset}
import org.apache.spark.sql.functions.{
  broadcast,
  coalesce,
  col,
  concat,
  count,
  lit,
  max,
  sum,
  trim,
  udf,
  upper,
  when
}

/** How many current drug rows there are, and how many suspect rows among them have an unresolved name. */
final case class DrugRowCounts(currentRows: Long, unresolvedSuspectRows: Long)

/** How many current rows a detail table read, and how many of them it rejected. */
final case class RowCounts(currentRows: Long, rejected: Long)

/** The four case detail tables, as transforms without side effects.
  *
  * Raw DRUG, REAC, OUTC and INDI hold rows for every version of every case. Each transform first keeps the
  * rows of the versions that `clean.case` kept, by `primaryid`.
  */
object CaseDetailTransforms {

  val Source: String = "faers"

  val PrimarySuspect: String = "PS"
  val SecondarySuspect: String = "SS"

  /** The outcome codes FAERS defines. */
  val OutcomeCodes: Seq[String] = Seq("DE", "LT", "HO", "DS", "CA", "RI", "OT")

  val EmptyReaction: String = "empty reaction term"
  val UnknownOutcome: String = "unknown outcome code"

  /** The join key of a drug row into `clean.drug_xref`, built by S2's own function. */
  private val drugKey =
    udf((drugname: String, prodAi: String) => DrugIdentity.faersKey(drugname, Option(prodAi)))

  private def role: Column = upper(trim(col("role_cod")))

  /** The rows that belong to a case version kept in `clean.case`. The join is on `primaryid`: joining on
    * `caseid` alone would bring back superseded versions, and `Case.quarter` can differ from the file
    * quarter.
    */
  def currentRows[T](rows: Dataset[T], cases: Dataset[Case]): DataFrame =
    rows.toDF().join(cases.select(col("primaryid")), Seq("primaryid"), "left_semi")

  /** `rawName` and `rxcui` of the names that resolved. A combination has several rows. */
  private def resolved(xref: Dataset[DrugXref]): DataFrame =
    xref.where(col("rxcui").isNotNull).select(col("rawName"), col("rxcui"))

  /** One row per case and suspect ingredient. A drug listed twice, or under two names, counts once; primary
    * suspect wins over secondary. Concomitant and interacting drugs are left out, and so is a drug whose name
    * did not resolve.
    */
  def caseDrug(drug: Dataset[FaersDrug], cases: Dataset[Case], xref: Dataset[DrugXref]): Dataset[CaseDrug] = {
    import drug.sparkSession.implicits._
    // names become identifiers first, without a shuffle; the join to the kept versions then moves short rows
    val suspects = drug
      .toDF()
      .where(role.isin(PrimarySuspect, SecondarySuspect))
      .select(
        col("primaryid"),
        col("caseid"),
        when(role === PrimarySuspect, 1).otherwise(0).as("primary"),
        drugKey(col("drugname"), col("prod_ai")).as("rawName")
      )
      .join(broadcast(resolved(xref)), Seq("rawName"))
      .select(col("primaryid"), col("caseid"), col("rxcui"), col("primary"))
    currentRows(suspects, cases)
      .groupBy(col("caseid"), col("rxcui"))
      .agg(max(col("primary")).as("ps"))
      .select(
        col("caseid"),
        col("rxcui"),
        when(col("ps") === 1, PrimarySuspect).otherwise(SecondarySuspect).as("role")
      )
      .as[CaseDrug]
  }

  /** The current drug rows, and the suspect rows among them whose name has no `rxcui`. Those rows are
    * counted, not rejected: there are many, and each string is already in `drug_xref` with method `none`.
    */
  def drugRowCounts(
      drug: Dataset[FaersDrug],
      cases: Dataset[Case],
      xref: Dataset[DrugXref]
  ): DrugRowCounts = {
    val names = resolved(xref).select(col("rawName")).distinct().withColumn("hit", lit(true))
    val flagged = drug
      .toDF()
      .select(
        col("primaryid"),
        role.isin(PrimarySuspect, SecondarySuspect).as("suspect"),
        drugKey(col("drugname"), col("prod_ai")).as("rawName")
      )
      .join(broadcast(names), Seq("rawName"), "left")
      .select(col("primaryid"), (col("suspect") && col("hit").isNull).as("unresolvedSuspect"))
    val row = currentRows(flagged, cases)
      .agg(count(lit(1)), coalesce(sum(when(col("unresolvedSuspect"), 1L).otherwise(0L)), lit(0L)))
      .head()
    DrugRowCounts(row.getLong(0), row.getLong(1))
  }

  /** One row per case and reaction term (upper-cased and trimmed). An empty term becomes a reject. */
  def caseReaction(
      reac: Dataset[FaersReac],
      cases: Dataset[Case],
      runId: String
  ): (Dataset[CaseReaction], Dataset[Reject]) = {
    import reac.sparkSession.implicits._
    val current = currentReactions(reac, cases)
    val rows = current.where(!emptyTerm).select(col("caseid"), col("term")).distinct().as[CaseReaction]
    val rejects = rejected(current.where(emptyTerm), col("pt"), "raw.faers_reac", EmptyReaction, runId)
    (rows, rejects)
  }

  /** The current reaction rows and how many of them `caseReaction` rejects, in one pass. */
  def reactionRowCounts(reac: Dataset[FaersReac], cases: Dataset[Case]): RowCounts =
    rowCounts(currentReactions(reac, cases), emptyTerm)

  /** The current outcome rows and how many of them `caseOutcome` rejects, in one pass. */
  def outcomeRowCounts(outc: Dataset[FaersOutc], cases: Dataset[Case]): RowCounts =
    rowCounts(currentOutcomes(outc, cases), !knownOutcome)

  private def currentReactions(reac: Dataset[FaersReac], cases: Dataset[Case]): DataFrame =
    currentRows(reac, cases).withColumn("term", upper(trim(col("pt"))))

  private def currentOutcomes(outc: Dataset[FaersOutc], cases: Dataset[Case]): DataFrame =
    currentRows(outc, cases).withColumn("outcome", upper(trim(col("outc_cod"))))

  private def emptyTerm: Column = col("term") === ""

  private def knownOutcome: Column = col("outcome").isin(OutcomeCodes: _*)

  private def rowCounts(current: DataFrame, bad: Column): RowCounts = {
    val row = current.agg(count(lit(1)), coalesce(sum(when(bad, 1L).otherwise(0L)), lit(0L))).head()
    RowCounts(row.getLong(0), row.getLong(1))
  }

  /** One row per case and outcome code. A code FAERS does not define becomes a reject. */
  def caseOutcome(
      outc: Dataset[FaersOutc],
      cases: Dataset[Case],
      runId: String
  ): (Dataset[CaseOutcome], Dataset[Reject]) = {
    import outc.sparkSession.implicits._
    val current = currentOutcomes(outc, cases)
    val rows = current.where(knownOutcome).select(col("caseid"), col("outcome")).distinct().as[CaseOutcome]
    val rejects =
      rejected(current.where(!knownOutcome), col("outc_cod"), "raw.faers_outc", UnknownOutcome, runId)
    (rows, rejects)
  }

  /** One row per case, ingredient and indication term. The indication is attached to the drug with the same
    * sequence number in the same case version, whatever that drug's role. Terms are kept as reported.
    */
  def caseIndication(
      indi: Dataset[FaersIndi],
      drug: Dataset[FaersDrug],
      cases: Dataset[Case],
      xref: Dataset[DrugXref]
  ): Dataset[CaseIndication] = {
    import indi.sparkSession.implicits._
    // every drug row as (version, sequence number, ingredient), without a shuffle. Rows of superseded
    // versions need no filter here: they match no current indication row in the join below
    val drugs = drug
      .toDF()
      .select(
        col("primaryid"),
        col("drug_seq").as("indi_drug_seq"),
        drugKey(col("drugname"), col("prod_ai")).as("rawName")
      )
      .join(broadcast(resolved(xref)), Seq("rawName"))
      .select(col("primaryid"), col("indi_drug_seq"), col("rxcui"))
    currentRows(indi, cases)
      .select(col("primaryid"), col("caseid"), col("indi_drug_seq"), upper(trim(col("indi_pt"))).as("term"))
      .where(col("term") =!= "")
      .join(drugs, Seq("primaryid", "indi_drug_seq"))
      .select(col("caseid"), col("rxcui"), col("term"))
      .distinct()
      .as[CaseIndication]
  }

  /** Rejects of a stage that reads a table: `file` is the table name and `line` is 0. */
  private def rejected(
      rows: DataFrame,
      value: Column,
      table: String,
      reason: String,
      runId: String
  ): Dataset[Reject] = {
    import rows.sparkSession.implicits._
    rows
      .select(
        lit(Source).as("source"),
        lit(table).as("file"),
        lit(0L).as("line"),
        concat(col("primaryid").cast("string"), lit(":"), coalesce(value, lit(""))).as("raw"),
        lit(reason).as("reason"),
        lit(runId).as("runId")
      )
      .as[Reject]
  }
}
