package medsignal.quality

import java.nio.file.Files
import java.time.Instant

import com.typesafe.config.ConfigFactory
import medsignal.common.{Delta, RunMetric, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.quality.Fixtures.{metric, parts, partCheck, widgetCheck, widgets}
import medsignal.run.StageRegistry
import org.scalatest.{BeforeAndAfterEach, EitherValues}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class QualityStageSpec
    extends AnyFlatSpec
    with should.Matchers
    with SparkTestSession
    with BeforeAndAfterEach
    with EitherValues {

  import spark.implicits._

  /** Every test gets an empty data folder of its own, inside the suite's, so no test sees another's tables.
    */
  override protected def beforeEach(): Unit = {
    super.beforeEach()
    System.setProperty("medsignal.dataDir", Files.createTempDirectory(dataDir, "test").toString)
    ConfigFactory.invalidateCaches()
  }

  private val limits = QualitySettings(
    rowCount = RowCountLimits(maxDropShare = 0.05, maxGrowthShare = 0.50),
    rejects = RejectLimits(maxShare = 0.01, perStage = Map.empty),
    maxAgeDays = Map.empty,
    extraction = ExtractionLimits(tolerance = 0.0, minPrecision = 0.0, minRecall = 0.0),
    tables = Nil
  )

  private val noon = Instant.parse("2026-12-03T12:00:00Z")

  private def stage(settings: QualitySettings, at: Instant = noon): QualityStage =
    new QualityStage(() => Right(settings), () => at)

  private def stageFor(tables: TableSpec*): QualityStage = stage(limits.copy(tables = tables))

  /** The stage as it runs `days` days after noon. */
  private def stageLater(days: Long, tables: TableSpec*): QualityStage =
    stage(limits.copy(tables = tables), noon.plusSeconds(days * 86400L))

  private val widgetTable = TableSpec.of[Widget]("clean.widget")
  private val partTable = TableSpec.of[Part]("results.Part")

  private def resultsOf(runId: String): Seq[CheckResult] =
    Delta
      .readOrEmpty[CheckResult](Tables.ops("check_result"))
      .filter(_.runId == runId)
      .collect()
      .toSeq
      .sortBy(r => (r.check, r.target))

  private def statuses(results: Seq[CheckResult]): Seq[(String, String, String)] =
    results.map(r => (r.check, r.target, r.status))

  behavior of "QualityStage"

  it should "fail the run with a clear message when a check fails, after writing every result" in {
    // the name column is gone and id 1 appears twice
    val broken = (widgets :+ Widget(1L, "bolt again", None)).toDS().drop("name")
    Delta.overwrite(broken, Tables.clean("widget"))
    Delta.overwrite(parts.toDS(), Tables.results("Part"))
    val ctx = testContext()

    val failure = intercept[QualityCheckFailed](stageFor(widgetTable, partTable).run(ctx))

    // one line per failed check, naming the check and the table
    failure.getMessage.split("\n").toSeq shouldBe Seq(
      "schema clean.widget: 1 column differs (allowed 0): name is missing",
      "keys clean.widget: 1 duplicated key (allowed 0)"
    )
    failure.failures.map(_.check) shouldBe Seq("schema", "keys")

    // the rows were written before the throw: the failures and the passes
    statuses(resultsOf(ctx.runId)) shouldBe Seq(
      ("ai_reader", "ai_score", "skipped"),
      ("ai_reader", "ai_section_read", "skipped"),
      ("extraction", "extraction_score", "skipped"),
      ("keys", "clean.widget", "fail"),
      ("keys", "results.Part", "pass"),
      ("rejects", "run_metrics", "skipped"),
      ("row_count", "clean.widget", "pass"),
      ("row_count", "results.Part", "pass"),
      ("schema", "clean.widget", "fail"),
      ("schema", "results.Part", "pass")
    )
    resultsOf(ctx.runId).find(r => r.check == "keys" && r.failed).flatMap(_.observed) shouldBe Some(1.0)
  }

  it should "skip an absent table, not fail it" in {
    Delta.overwrite(parts.toDS(), Tables.results("Part"))
    val ctx = testContext()

    // clean.widget was never written
    stageFor(widgetTable, partTable)
      .run(ctx) shouldBe StageResult(rowsIn = 3L, rowsOut = 10L, rowsRejected = 0L)

    val results = resultsOf(ctx.runId)
    statuses(results.filter(_.target == "clean.widget")) shouldBe Seq(
      ("keys", "clean.widget", "skipped"),
      ("row_count", "clean.widget", "skipped"),
      ("schema", "clean.widget", "skipped")
    )
    results.filter(_.target == "clean.widget").map(_.message).distinct shouldBe
      Seq("table clean.widget does not exist")
    results.exists(_.failed) shouldBe false
  }

  it should "skip only the schema check when the table exists and its class does not" in {
    Delta.overwrite(widgets.toDS(), Tables.clean("widget"))
    val fromConfig = TableSpec
      .fromConfig(
        ConfigFactory.parseString(
          """tables = [ { table = "clean.widget", class = "medsignal.later.Widget", keys = ["id"] } ]"""
        )
      )
      .value
    val ctx = testContext()

    stageFor(fromConfig: _*).run(ctx)

    statuses(resultsOf(ctx.runId).filter(_.target == "clean.widget")) shouldBe Seq(
      ("keys", "clean.widget", "pass"),
      ("row_count", "clean.widget", "pass"),
      ("schema", "clean.widget", "skipped")
    )
  }

  it should "return counts and write one row per check when everything passes" in {
    Delta.overwrite(widgets.toDS(), Tables.clean("widget"))
    val ctx = testContext()
    Delta.append(
      Seq(metric(ctx.runId, "raw.widgets", rowsIn = 200L, rowsRejected = 1L, Some("2026-12-01"))).toDS(),
      Tables.ops("run_metrics")
    )
    Delta.append(
      Seq(Score(0.91, 0.80, regressed = false, Fixtures.at)).toDS(),
      Tables.ops("extraction_score")
    )
    val settings = limits.copy(tables = Seq(widgetTable), maxAgeDays = Map("raw.widgets" -> 7))

    stage(settings).run(ctx) shouldBe StageResult(rowsIn = 7L, rowsOut = 9L, rowsRejected = 0L)

    val results = resultsOf(ctx.runId)
    statuses(results) shouldBe Seq(
      ("ai_reader", "ai_score", "skipped"),
      ("ai_reader", "ai_section_read", "skipped"),
      ("extraction", "extraction_score.precision", "pass"),
      ("extraction", "extraction_score.recall", "pass"),
      ("freshness", "raw.widgets", "pass"),
      ("keys", "clean.widget", "pass"),
      ("rejects", "raw.widgets", "pass"),
      ("row_count", "clean.widget", "pass"),
      ("schema", "clean.widget", "pass")
    )
    results.map(_.check).toSet shouldBe
      Set("schema", "row_count", "rejects", "freshness", "keys", "extraction", "ai_reader")
    results.map(_.checkedAt.toInstant).distinct shouldBe Seq(noon)
    // freshness is measured from the date of the run: 1 December to 3 December
    results.find(_.check == "freshness").flatMap(_.observed) shouldBe Some(2.0)

    // the stage leaves the metrics to the runner
    Delta.read[RunMetric](Tables.ops("run_metrics")).map(_.stage).collect().toSeq shouldBe Seq("raw.widgets")
  }

  it should "compare each table's row count with the one this stage recorded on the previous run" in {
    val many = (1L to 100L).map(id => Widget(id, s"widget $id", None))
    Delta.overwrite(many.toDS(), Tables.clean("widget"))
    val first = testContext()
    stageFor(widgetTable).run(first)
    resultsOf(first.runId).find(_.check == "row_count").map(_.message) shouldBe
      Some("100 rows, no previous count")

    Delta.overwrite(many.take(40).toDS(), Tables.clean("widget"))
    val second = testContext()
    intercept[QualityCheckFailed](stageLater(1L, widgetTable).run(second)).getMessage shouldBe
      "row_count clean.widget: 40 rows, 60% fewer than the previous 100 (allowed drop 5%)"

    // the newest earlier count is now 40, failed or not, so the same table passes on the next run
    val third = testContext()
    stageLater(2L, widgetTable).run(third)
    resultsOf(third.runId).find(_.check == "row_count").map(r => (r.status, r.message)) shouldBe
      Some(("pass", "40 rows, previous 40 (allowed 38 to 60)"))
  }

  it should "stop on a configuration mistake before any check runs" in {
    val unreadable = new QualityStage(() => Left("medsignal.quality: no such key"), () => noon)
    intercept[IllegalArgumentException](unreadable.run(testContext())).getMessage shouldBe
      "quality.checks: medsignal.quality: no such key"

    val misplaced = stageFor(TableSpec("warehouse.widget", Seq("id"), Left("no class")))
    intercept[IllegalArgumentException](misplaced.run(testContext())).getMessage should include(
      "'warehouse.widget'"
    )

    Delta.exists(Tables.ops("check_result")) shouldBe false
  }

  behavior of "the stage file quality.checks.conf"

  it should "register the stage for every cadence, to run always" in {
    val registered = StageRegistry.load().value.find(_.stage.name == "quality.checks")
    registered.map(_.always) shouldBe Some(true)
    registered.map(_.stage.cadences.size) shouldBe Some(4)
    registered.toSeq.flatMap(_.after) should (contain("clean.case") and contain("changes.events"))
    registered.toSeq.flatMap(_.after) should not contain "publish.serving"
    StageRunner.load("quality.checks").value shouldBe a[QualityStage]
  }

  it should "skip every check, with the shipped configuration, while none of the tables exists" in {
    val ctx = testContext()
    val shipped = StageRunner.load("quality.checks").value

    // 16 tables times 3 checks, rejects, 4 freshness limits, extraction
    shipped.run(ctx) shouldBe StageResult(rowsIn = 0L, rowsOut = 56L, rowsRejected = 0L)
    resultsOf(ctx.runId).map(_.status).distinct shouldBe Seq("skipped")
  }
}
