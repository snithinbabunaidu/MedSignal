package medsignal.clean.cases

import medsignal.common.{Cadence, Delta, RunContext, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.faers.{FaersDeleted, FaersDemo}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, max, min}
import org.slf4j.LoggerFactory

/** Builds `clean.case` in full from `raw.faers_demo` and `raw.faers_deleted`: one row per `caseid`.
  *
  * Superseded versions and deleted cases are not rejects: the raw rows are valid, they are just not the
  * current state of a case. Both counts are logged.
  */
final class CaseStage extends Stage {

  val name: String = CaseStage.Name

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val demo = Delta.read[FaersDemo](Tables.raw("faers_demo"))
    val deleted = Delta.readOrEmpty[FaersDeleted](Tables.raw("faers_deleted"))
    Delta.overwrite(CaseDedup.build(demo, deleted), CaseStage.path)

    val rowsIn = demo.count()
    val caseIds = demo.select($"caseid").distinct().count()
    val rowsOut = Delta.read[Case](CaseStage.path).count()
    CaseStage.log.info(
      s"$name: $rowsIn DEMO rows, ${rowsIn - caseIds} superseded versions removed, " +
        s"${caseIds - rowsOut} deleted cases removed, $rowsOut cases"
    )
    StageResult(rowsIn, rowsOut, 0L)
  }
}

/** The numbers `docs/results/S1.md` reports. */
final case class CaseMeasures(
    demoRows: Long,
    distinctCaseIds: Long,
    cases: Long,
    distinctCasesInTable: Long,
    deletedIdsListed: Long,
    deletedStillPresent: Long,
    partialDate: Long,
    noUsableDate: Long,
    quarterDiffersFromFile: Long,
    deletedSeenAfterList: Long
) {
  def supersededVersions: Long = demoRows - distinctCaseIds
  def deletedCasesRemoved: Long = distinctCaseIds - cases
}

object CaseStage {

  val Name: String = "clean.case"

  def path: String = Tables.clean("case")

  private val log = LoggerFactory.getLogger(classOf[CaseStage])

  /** Measures the stored table against its inputs. */
  def measure()(implicit spark: SparkSession): CaseMeasures = {
    import spark.implicits._

    val demo = Delta.read[FaersDemo](Tables.raw("faers_demo"))
    val deleted = Delta.readOrEmpty[FaersDeleted](Tables.raw("faers_deleted"))
    val cases = Delta.read[Case](path)
    val deletedIds = deleted.select($"caseid").distinct()

    // a deleted case that appears in a DEMO file of a later quarter than the list that deleted it
    val firstListed = deleted.groupBy($"caseid").agg(min($"quarter").as("listed"))
    val lastSeen = demo.groupBy($"caseid").agg(max($"quarter").as("seen"))
    val seenAfterList = firstListed.join(lastSeen, "caseid").where($"seen" > $"listed").count()

    CaseMeasures(
      demoRows = demo.count(),
      distinctCaseIds = demo.select($"caseid").distinct().count(),
      cases = cases.count(),
      distinctCasesInTable = cases.select($"caseid").distinct().count(),
      deletedIdsListed = deletedIds.count(),
      deletedStillPresent = cases.join(deletedIds, Seq("caseid"), "left_semi").count(),
      partialDate = cases.where($"dateIsPartial").count(),
      noUsableDate = cases.where($"receivedDate".isNull).count(),
      quarterDiffersFromFile = quarterDiffers(CaseDedup.dropDeleted(CaseDedup.latestVersions(demo), deleted)),
      deletedSeenAfterList = seenAfterList
    )
  }

  /** Kept rows whose case quarter is not the quarter of the file they came from. */
  def quarterDiffers(kept: Dataset[FaersDemo]): Long = {
    import kept.sparkSession.implicits._
    kept.filter(d => CaseDedup.quarterOf(d) != d.quarter).count()
  }

  /** `sbt "pipeline/runMain medsignal.clean.cases.CaseStage"` prints the measurements. */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal clean.case measurements")
    try {
      val m = measure()
      println(
        Seq(
          s"DEMO rows read: ${m.demoRows}",
          s"distinct caseid: ${m.distinctCaseIds}",
          s"superseded versions removed: ${m.supersededVersions}",
          s"deleted case ids listed (distinct): ${m.deletedIdsListed}",
          s"deleted cases removed: ${m.deletedCasesRemoved}",
          s"final rows: ${m.cases} (distinct caseid ${m.distinctCasesInTable})",
          s"deleted case ids still present: ${m.deletedStillPresent}",
          s"cases with a partial date: ${m.partialDate}",
          s"cases with no usable date: ${m.noUsableDate}",
          s"cases whose quarter differs from the file quarter: ${m.quarterDiffersFromFile}",
          s"deleted case ids seen in a DEMO file after the quarter of their list: ${m.deletedSeenAfterList}"
        ).mkString("\n")
      )
    } finally spark.stop()
  }
}
