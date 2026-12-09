package medsignal.incremental.faers

import io.delta.tables.DeltaTable
import medsignal.clean.cases.{Case, CaseDedup}
import medsignal.common.Delta
import medsignal.raw.faers.{FaersDeleted, FaersDemo}
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.functions.col

/** Merging the cases of one new quarter into `clean.case`.
  *
  * The rules are S1's, through S1's own functions: within the quarter the highest version of a case wins, a
  * case on any deleted list is left out, and a raw row becomes a `Case` the same way.
  */
object CaseMerge {

  /** One `Case` per `caseid` of the quarter's DEMO rows, without the cases on any deleted list.
    *
    * @param deleted
    *   every deleted list loaded so far, not only this quarter's
    */
  def candidates(quarterDemo: Dataset[FaersDemo], deleted: Dataset[FaersDeleted]): Dataset[Case] =
    CaseDedup.build(quarterDemo, deleted)

  /** The candidates that replace or extend `current`: a case that is not there yet, or one whose version is
    * at least the current one.
    *
    * Equal versions follow S1's tie rule, under which the row from the later file wins: quarters are loaded
    * oldest first, so the candidate is from the later file. An older version that arrives later is ignored.
    */
  def newer(candidates: Dataset[Case], current: Dataset[Case]): Dataset[Case] = {
    import candidates.sparkSession.implicits._
    val versions = current.select(col("caseid"), col("caseversion").as("currentVersion"))
    candidates
      .join(versions, Seq("caseid"), "left")
      .where(col("currentVersion").isNull || col("caseversion") >= col("currentVersion"))
      .drop("currentVersion")
      .as[Case]
  }

  /** Upserts the cases by `caseid`. Creates the table when it does not exist. */
  def merge(cases: Dataset[Case], path: String): Unit = Delta.merge(cases, path, Seq("caseid"))

  /** Deletes every row of the table whose `caseid` is in `caseIds` (one column, `caseid`). A table that does
    * not exist is left alone. Deleting twice is the same as deleting once.
    */
  def deleteCases(path: String, caseIds: DataFrame): Unit =
    if (Delta.exists(path))
      DeltaTable
        .forPath(caseIds.sparkSession, path)
        .as("t")
        .merge(caseIds.select(col("caseid")).distinct().as("d"), "t.caseid = d.caseid")
        .whenMatched()
        .delete()
        .execute()
}
