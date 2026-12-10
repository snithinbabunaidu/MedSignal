package medsignal.incremental.faers

import medsignal.clean.casedetail.CaseDetailTransforms
import medsignal.clean.cases.Case
import medsignal.common.{Delta, Rejects, Tables}
import medsignal.identity.{DrugIdentity, DrugXref}
import medsignal.raw.faers.{FaersDemo, FaersDrug, FaersIndi, FaersOutc, FaersReac}
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{broadcast, col}

/** Replaces the rows of the four case detail tables for the cases a new quarter changed.
  *
  * The rows of every affected case are deleted, and the rows of the merged cases are built again by S3's own
  * transforms from the raw rows of the version that won. Delete-then-append can be repeated safely.
  */
object CaseDetailRefresh {

  val Tables4: Seq[String] = Seq("case_drug", "case_reaction", "case_outcome", "case_indication")

  /** The quarters, up to `upTo`, whose files hold the versions kept in `merged`. Usually the new quarter
    * alone; more when the same version of a case was sent in two quarterly files, in which case a full
    * rebuild reads its rows from both.
    */
  def quartersOf(demo: Dataset[FaersDemo], merged: Dataset[Case], upTo: String): Seq[String] = {
    import demo.sparkSession.implicits._
    demo
      .where(col("quarter") <= upTo)
      .join(broadcast(merged.select(col("primaryid"))), Seq("primaryid"), "left_semi")
      .select(col("quarter"))
      .distinct()
      .as[String]
      .collect()
      .toSeq
      .sorted
  }

  /** @param merged
    *   the cases inserted or replaced by the new quarter
    * @param affected
    *   the `caseid`s whose rows are removed first: the merged cases and the cases deleted by the quarter's
    *   list (one column, `caseid`)
    * @return
    *   the number of rejects written (an empty reaction term, an unknown outcome code)
    */
  def refresh(merged: Dataset[Case], affected: DataFrame, upTo: String, runId: String)(implicit
      spark: SparkSession
  ): Long = {
    import spark.implicits._

    val quarters = quartersOf(Delta.read[FaersDemo](Tables.raw("faers_demo")), merged, upTo)
    def raw[T: org.apache.spark.sql.Encoder](table: String): Dataset[T] =
      Delta.read[T](Tables.raw(table)).where(col("quarter").isin(quarters: _*))
    val drug = raw[FaersDrug]("faers_drug")
    val xref = Delta.read[DrugXref](DrugIdentity.path)

    val (reactions, reactionRejects) =
      CaseDetailTransforms.caseReaction(raw[FaersReac]("faers_reac"), merged, runId)
    val (outcomes, outcomeRejects) =
      CaseDetailTransforms.caseOutcome(raw[FaersOutc]("faers_outc"), merged, runId)

    replace("case_drug", affected, CaseDetailTransforms.caseDrug(drug, merged, xref))
    replace("case_reaction", affected, reactions)
    replace("case_outcome", affected, outcomes)
    replace(
      "case_indication",
      affected,
      CaseDetailTransforms.caseIndication(raw[FaersIndi]("faers_indi"), drug, merged, xref)
    )

    val rejects = reactionRejects.union(outcomeRejects).collect()
    if (rejects.nonEmpty) Rejects.write(rejects.toSeq.toDS())
    rejects.length.toLong
  }

  private def replace[T](table: String, affected: DataFrame, rows: Dataset[T]): Unit = {
    val path = Tables.clean(table)
    // the new rows are computed before the old ones are removed, so a failure here changes nothing
    val held = rows.localCheckpoint()
    CaseMerge.deleteCases(path, affected)
    Delta.append(held, path)
  }
}
