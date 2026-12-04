package medsignal.clean.cases

import medsignal.common.{Cadence, Delta, RunMetric, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.raw.faers.{FaersDeleted, FaersDemo}
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class CaseStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def demo(
      caseid: Long,
      version: Int,
      quarter: String,
      init: Option[String],
      fda: Option[String]
  ): FaersDemo =
    FaersDemo(
      caseid * 10 + version,
      caseid,
      version,
      fda,
      init,
      None,
      Some(50.0),
      Some("YR"),
      Some("M"),
      Some("US"),
      Some("CN"),
      quarter
    )

  private val rows = Seq(
    demo(100, 1, "2024Q1", Some("20240105"), Some("20240105")),
    demo(100, 2, "2024Q2", Some("20240105"), Some("20240420")), // follow-up: stays in 2024Q1
    demo(200, 1, "2024Q1", Some("20240210"), Some("20240210")),
    demo(300, 1, "2024Q2", Some("20240501"), Some("202405")), // partial date
    demo(400, 1, "2024Q2", None, None), // no usable date: takes the file quarter
    demo(500, 1, "2024Q1", Some("20240301"), Some("20240301")), // deleted in 2024Q2, seen again in 2024Q3
    demo(500, 2, "2024Q3", Some("20240301"), Some("20240801")),
    demo(600, 1, "2024Q3", Some("20231230"), Some("20240702")) // first received in an earlier quarter
  )

  private val deleted = Seq(FaersDeleted(500L, "2024Q2"), FaersDeleted(777L, "2024Q2"))

  /** Writes the raw tables and runs the stage through the runner, once for the suite. */
  private lazy val first: (String, StageResult) = {
    Delta.overwrite(rows.toDS(), Tables.raw("faers_demo"), Seq("quarter"))
    Delta.overwrite(deleted.toDS(), Tables.raw("faers_deleted"), Seq("quarter"))
    val ctx = testContext(Cadence.Full)
    (ctx.runId, StageRunner.run(new CaseStage(), ctx))
  }

  private def table: Array[Case] = Delta.read[Case](Tables.clean("case")).collect().sortBy(_.caseid)

  behavior of "CaseStage"

  it should "return the DEMO rows read and the cases written" in {
    first._2 shouldBe StageResult(8L, 5L, 0L)
  }

  it should "write one row per caseid, with the latest version and without deleted cases" in {
    first._2.rowsOut shouldBe 5L
    val cases = table
    cases.map(_.caseid) shouldBe Array(100L, 200L, 300L, 400L, 600L)
    cases.map(_.caseid).distinct should have length cases.length.toLong
    cases.map(c => (c.caseid, c.primaryid, c.caseversion, c.quarter)) shouldBe Array(
      (100L, 1002L, 2, "2024Q1"),
      (200L, 2001L, 1, "2024Q1"),
      (300L, 3001L, 1, "2024Q2"),
      (400L, 4001L, 1, "2024Q2"),
      (600L, 6001L, 1, "2023Q4")
    )
    cases.filter(_.dateIsPartial).map(_.caseid) shouldBe Array(300L)
    cases.filter(_.receivedDate.isEmpty).map(_.caseid) shouldBe Array(400L)
  }

  it should "write a table whose schema equals Case" in {
    first._2.rowsOut shouldBe 5L
    val written = spark.read.format("delta").load(Tables.clean("case")).schema
    written
      .map(f => (f.name, f.dataType)) shouldBe Encoders.product[Case].schema.map(f => (f.name, f.dataType))
  }

  it should "have its metrics row written by the runner" in {
    val runId = first._1
    val metrics = Delta
      .read[RunMetric](Tables.ops("run_metrics"))
      .filter(m => m.runId == runId && m.stage == "clean.case")
      .collect()
    metrics.map(m => (m.rowsIn, m.rowsOut, m.rowsRejected)) shouldBe Array((8L, 5L, 0L))
  }

  it should "give the same table when run again" in {
    first._2.rowsOut shouldBe 5L
    val before = table.toSeq
    new CaseStage().run(testContext(Cadence.Quarterly)) shouldBe StageResult(8L, 5L, 0L)
    table.toSeq shouldBe before
  }

  it should "work when there is no deleted list at all" in {
    first._2.rowsOut shouldBe 5L
    CaseDedup.build(rows.toDS(), spark.emptyDataset[FaersDeleted]).count() shouldBe 6L
  }

  it should "be registered as clean.case, after raw.faers" in {
    val stage = StageRunner.load("clean.case")
    stage.map(_.name) shouldBe Right("clean.case")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Quarterly, Cadence.Full))
  }

  behavior of "CaseStage.measure"

  it should "count what was removed and what is unusual about the dates" in {
    first._2.rowsOut shouldBe 5L
    val m = CaseStage.measure()
    m shouldBe CaseMeasures(
      demoRows = 8L,
      distinctCaseIds = 6L,
      cases = 5L,
      distinctCasesInTable = 5L,
      deletedIdsListed = 2L,
      deletedStillPresent = 0L,
      partialDate = 1L,
      noUsableDate = 1L,
      quarterDiffersFromFile = 2L,
      deletedSeenAfterList = 1L
    )
    m.supersededVersions shouldBe 2L
    m.deletedCasesRemoved shouldBe 1L
  }
}
