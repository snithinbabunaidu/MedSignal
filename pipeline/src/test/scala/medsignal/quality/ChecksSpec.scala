package medsignal.quality

import java.sql.Timestamp
import java.time.LocalDate

import medsignal.common.SparkTestSession
import medsignal.quality.Fixtures.{at, metric, partCheck, parts, widgetCheck, widgets}
import org.apache.spark.sql.Encoders
import org.apache.spark.sql.functions.col
import org.apache.spark.sql.types.{ArrayType, IntegerType, LongType, StringType, StructField, StructType}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ChecksSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val run = CheckRun("run-2", at)
  private val widgetSchema: StructType = Encoders.product[Widget].schema

  private def only(results: Seq[CheckResult]): CheckResult = {
    results should have length 1
    results.head
  }

  // ---- schema

  behavior of "Checks.schema"

  it should "pass when the columns and types match, whatever the order and nullability" in {
    // as a table read back from Delta: every column nullable, and here in another order too
    val actual = StructType(widgetSchema.fields.reverse.map(_.copy(nullable = true)))
    actual should not be widgetSchema
    val result = only(Checks.schema(run, "clean.widget", actual, Right(widgetSchema)))
    result.status shouldBe CheckResult.Pass
    result.check shouldBe "schema"
    result.target shouldBe "clean.widget"
    result.observed shouldBe Some(0.0)
    result.runId shouldBe "run-2"
    result.checkedAt shouldBe at
  }

  it should "ignore nullability inside a nested column" in {
    val actual = parts.toDS().schema
    val expected = StructType(
      Seq(
        StructField("widgetId", LongType, nullable = true),
        StructField("position", IntegerType, nullable = true),
        StructField("tags", ArrayType(StringType, containsNull = false), nullable = false)
      )
    )
    expected should not be actual
    only(Checks.schema(run, "results.Part", actual, Right(expected))).status shouldBe CheckResult.Pass
  }

  it should "fail when a column is missing" in {
    val actual = widgets.toDS().drop("name").schema
    val result = only(Checks.schema(run, "clean.widget", actual, Right(widgetSchema)))
    result.status shouldBe CheckResult.Fail
    result.observed shouldBe Some(1.0)
    result.threshold shouldBe Some(0.0)
    result.line shouldBe "schema clean.widget: 1 column differs (allowed 0): name is missing"
  }

  it should "fail when a type differs" in {
    val actual = widgets.toDS().withColumn("id", col("id").cast("string")).schema
    val result = only(Checks.schema(run, "clean.widget", actual, Right(widgetSchema)))
    result.status shouldBe CheckResult.Fail
    result.message should include("id is string, expected bigint")
  }

  it should "fail on a column the case class does not have, and name every difference" in {
    val actual = widgets.toDS().drop("weight").withColumn("colour", col("name")).schema
    val result = only(Checks.schema(run, "clean.widget", actual, Right(widgetSchema)))
    result.status shouldBe CheckResult.Fail
    result.observed shouldBe Some(2.0)
    result.message shouldBe "2 columns differ (allowed 0): weight is missing; colour is not in the case class"
  }

  it should "be skipped when the case class is not known" in {
    val result =
      only(Checks.schema(run, "clean.widget", widgetSchema, Left("class x.Y is not on the classpath")))
    result.status shouldBe CheckResult.Skipped
    result.message shouldBe "class x.Y is not on the classpath"
    result.observed shouldBe None
  }

  // ---- row count

  behavior of "Checks.rowCount"

  private val rowLimits = RowCountLimits(maxDropShare = 0.05, maxGrowthShare = 0.50)

  it should "pass with no previous count" in {
    val result = only(Checks.rowCount(run, "clean.widget", 120L, None, rowLimits))
    result.status shouldBe CheckResult.Pass
    result.message should include("no previous count")
    result.observed shouldBe Some(120.0)
  }

  it should "pass inside the tolerance, at both edges" in {
    Checks.rowCount(run, "clean.widget", 95L, Some(100.0), rowLimits).head.status shouldBe CheckResult.Pass
    Checks.rowCount(run, "clean.widget", 150L, Some(100.0), rowLimits).head.status shouldBe CheckResult.Pass
    Checks.rowCount(run, "clean.widget", 100L, Some(100.0), rowLimits).head.status shouldBe CheckResult.Pass
  }

  it should "fail on a drop beyond tolerance" in {
    val result = only(Checks.rowCount(run, "clean.widget", 94L, Some(100.0), rowLimits))
    result.status shouldBe CheckResult.Fail
    result.observed shouldBe Some(94.0)
    result.threshold shouldBe Some(95.0)
    result.line shouldBe "row_count clean.widget: 94 rows, 6% fewer than the previous 100 (allowed drop 5%)"
  }

  it should "fail on growth beyond tolerance" in {
    val result = only(Checks.rowCount(run, "clean.widget", 151L, Some(100.0), rowLimits))
    result.status shouldBe CheckResult.Fail
    result.threshold shouldBe Some(150.0)
    result.message shouldBe "151 rows, 51% more than the previous 100 (allowed growth 50%)"
  }

  it should "pass when the previous count was zero" in {
    Checks.rowCount(run, "clean.widget", 10L, Some(0.0), rowLimits).head.status shouldBe CheckResult.Pass
  }

  // the daily run of docs/results/C3.md: 42 new events on a change log of 51 rows
  private val logLimits = rowLimits.copy(appendOnly = Set("results.ChangeEvent"))

  it should "let an append-only table grow by any amount" in {
    val result = only(Checks.rowCount(run, "results.ChangeEvent", 93L, Some(51.0), logLimits))
    result.status shouldBe CheckResult.Pass
    result.observed shouldBe Some(93.0)
    result.threshold shouldBe Some(51.0)
    result.message shouldBe "93 rows, previous 51 (append-only table, no growth limit)"
    Checks.rowCount(run, "results.ChangeEvent", 51L, Some(51.0), logLimits).head.status shouldBe
      CheckResult.Pass
    Checks.rowCount(run, "results.ChangeEvent", 5100L, Some(51.0), logLimits).head.status shouldBe
      CheckResult.Pass
  }

  it should "fail an append-only table that lost a row, however small the share" in {
    // 1.08% is inside the 5% another table may drop
    val result = only(Checks.rowCount(run, "results.ChangeEvent", 92L, Some(93.0), logLimits))
    result.status shouldBe CheckResult.Fail
    result.observed shouldBe Some(92.0)
    result.threshold shouldBe Some(93.0)
    result.line shouldBe
      "row_count results.ChangeEvent: 92 rows, 1.08% fewer than the previous 93 " +
      "(append-only table, no drop allowed)"
  }

  it should "keep the growth limit for a table that is not append-only" in {
    val result = only(Checks.rowCount(run, "results.Signal", 93L, Some(51.0), logLimits))
    result.status shouldBe CheckResult.Fail
    result.threshold shouldBe Some(76.5)
    result.line shouldBe
      "row_count results.Signal: 93 rows, 82.35% more than the previous 51 (allowed growth 50%)"
  }

  behavior of "Checks.previousRowCounts"

  it should "take the newest row count of an earlier run for each table" in {
    def counted(runId: String, table: String, rows: Double, time: String): CheckResult =
      CheckRun(runId, Timestamp.valueOf(time)).pass("row_count", table, Some(rows), None, "")
    val history = Seq(
      counted("run-0", "clean.widget", 80.0, "2026-12-01 10:00:00"),
      counted("run-1", "clean.widget", 100.0, "2026-12-02 10:00:00"),
      counted("run-1", "results.Part", 7.0, "2026-12-02 10:00:00"),
      // not earlier: the run being checked
      counted("run-2", "clean.widget", 999.0, "2026-12-03 10:00:00"),
      // not a count: another check, and a skipped row
      CheckRun("run-1", Timestamp.valueOf("2026-12-02 11:00:00"))
        .pass("keys", "clean.widget", Some(0.0), Some(0.0), ""),
      CheckRun("run-1", Timestamp.valueOf("2026-12-02 12:00:00")).skipped("row_count", "clean.other", "")
    ).toDS()
    Checks.previousRowCounts(history, "run-2") shouldBe Map("clean.widget" -> 100.0, "results.Part" -> 7.0)
  }

  it should "be empty when there is no history" in {
    Checks.previousRowCounts(spark.emptyDataset[CheckResult], "run-2") shouldBe empty
  }

  // ---- rejects

  behavior of "Checks.rejects"

  private val rejectLimits = RejectLimits(maxShare = 0.01, perStage = Map.empty)

  it should "pass when every stage is within the threshold" in {
    val metrics = Seq(metric("run-2", "raw.faers", 1000L, 10L), metric("run-2", "raw.labels", 50L, 0L)).toDS()
    val results = Checks.rejects(run, metrics, rejectLimits)
    results.map(r => (r.target, r.status)) shouldBe
      Seq(("raw.faers", CheckResult.Pass), ("raw.labels", CheckResult.Pass))
    results.head.observed shouldBe Some(0.01)
    results.head.threshold shouldBe Some(0.01)
  }

  it should "fail when a stage is over its threshold" in {
    val metrics = Seq(metric("run-2", "raw.faers", 1000L, 25L), metric("run-2", "raw.labels", 50L, 0L)).toDS()
    val results = Checks.rejects(run, metrics, rejectLimits)
    val failed = only(results.filter(_.failed))
    failed.observed shouldBe Some(0.025)
    failed.line shouldBe "rejects raw.faers: 2.5% of 1000 rows rejected (allowed 1%)"
    results.filterNot(_.failed).map(_.target) shouldBe Seq("raw.labels")
  }

  it should "apply a per-stage override" in {
    val metrics =
      Seq(metric("run-2", "raw.faers", 1000L, 25L), metric("run-2", "raw.labels", 1000L, 25L)).toDS()
    val results = Checks.rejects(run, metrics, rejectLimits.copy(perStage = Map("raw.faers" -> 0.03)))
    results.map(r => (r.target, r.status, r.threshold)) shouldBe Seq(
      ("raw.faers", CheckResult.Pass, Some(0.03)),
      ("raw.labels", CheckResult.Fail, Some(0.01))
    )
  }

  it should "look only at this run, and only at stages that read rows" in {
    val metrics = Seq(
      metric("run-1", "raw.faers", 1000L, 900L),
      metric("run-2", "raw.recalls", 0L, 0L),
      metric("run-2", "raw.labels", 50L, 0L)
    ).toDS()
    Checks.rejects(run, metrics, rejectLimits).map(_.target) shouldBe Seq("raw.labels")
  }

  it should "be skipped when no stage of this run read any rows" in {
    val metrics = Seq(metric("run-1", "raw.faers", 1000L, 900L)).toDS()
    val result = only(Checks.rejects(run, metrics, rejectLimits))
    result.status shouldBe CheckResult.Skipped
    result.target shouldBe "run_metrics"
  }

  // ---- freshness

  behavior of "Checks.freshness"

  private val runDate = LocalDate.parse("2026-12-03")
  private val ages = Map("raw.labels" -> 7, "raw.recalls" -> 14)

  it should "pass when the newest source date of any run is recent enough" in {
    val metrics = Seq(
      metric("run-0", "raw.labels", 5L, 0L, Some("2026-11-01")),
      metric("run-1", "raw.labels", 5L, 0L, Some("2026-11-26")),
      metric("run-2", "raw.labels", 0L, 0L, None),
      metric("run-2", "raw.recalls", 3L, 0L, Some("20261119"))
    ).toDS()
    val results = Checks.freshness(run, metrics, ages, runDate)
    results.map(r => (r.target, r.status, r.observed, r.threshold)) shouldBe Seq(
      ("raw.labels", CheckResult.Pass, Some(7.0), Some(7.0)),
      ("raw.recalls", CheckResult.Pass, Some(14.0), Some(14.0))
    )
  }

  it should "fail when the newest source date is too old" in {
    val metrics = Seq(
      metric("run-1", "raw.labels", 5L, 0L, Some("2026-11-25")),
      metric("run-2", "raw.recalls", 3L, 0L, Some("2026-12-01"))
    ).toDS()
    val failed = only(Checks.freshness(run, metrics, ages, runDate).filter(_.failed))
    failed.observed shouldBe Some(8.0)
    failed.threshold shouldBe Some(7.0)
    failed.line shouldBe "freshness raw.labels: newest source date 2026-11-25 is 8 days old (allowed 7)"
  }

  it should "skip a stage that never recorded a source date" in {
    val metrics = Seq(metric("run-2", "raw.labels", 5L, 0L, None)).toDS()
    val results = Checks.freshness(run, metrics, ages, runDate)
    results.map(r => (r.target, r.status)) shouldBe
      Seq(("raw.labels", CheckResult.Skipped), ("raw.recalls", CheckResult.Skipped))
  }

  it should "fail on a source date it cannot read" in {
    val metrics = Seq(metric("run-2", "raw.labels", 5L, 0L, Some("last week"))).toDS()
    val result = only(Checks.freshness(run, metrics, Map("raw.labels" -> 7), runDate))
    result.status shouldBe CheckResult.Fail
    result.message should include("cannot read the newest source date 'last week'")
  }

  it should "check nothing when no stage has a limit" in {
    Checks.freshness(
      run,
      Seq(metric("run-2", "raw.labels", 5L, 0L)).toDS(),
      Map.empty,
      runDate
    ) shouldBe empty
  }

  behavior of "Checks.sourceDate"

  it should "read a date, a compact date, a time stamp and a quarter" in {
    Checks.sourceDate("2024-09-30") shouldBe Some(LocalDate.parse("2024-09-30"))
    Checks.sourceDate("20240930") shouldBe Some(LocalDate.parse("2024-09-30"))
    Checks.sourceDate("2024-09-30T23:59:59Z") shouldBe Some(LocalDate.parse("2024-09-30"))
    Checks.sourceDate("2024Q3") shouldBe Some(LocalDate.parse("2024-09-30"))
    Checks.sourceDate("2024Q4") shouldBe Some(LocalDate.parse("2024-12-31"))
    Checks.sourceDate("2024Q5") shouldBe None
    Checks.sourceDate("") shouldBe None
  }

  // ---- keys

  behavior of "Checks.keys"

  it should "pass when every key is unique, for one column and for several" in {
    val one = only(Checks.keys(run, "clean.widget", widgets.toDF(), Seq("id")))
    one.status shouldBe CheckResult.Pass
    one.observed shouldBe Some(0.0)
    // widgetId alone repeats; the pair does not
    only(Checks.keys(run, "results.Part", parts.toDF(), Seq("widgetId", "position"))).status shouldBe
      CheckResult.Pass
  }

  it should "fail on a duplicated key, with the number of duplicated keys observed" in {
    val rows = (widgets ++ Seq(
      Widget(1L, "bolt again", None),
      Widget(1L, "third bolt", None),
      Widget(2L, "nut again", None)
    ))
      .toDF()
    val result = only(Checks.keys(run, "clean.widget", rows, Seq("id")))
    result.status shouldBe CheckResult.Fail
    // ids 1 and 2 are duplicated; id 1 appearing three times still counts once
    result.observed shouldBe Some(2.0)
    result.threshold shouldBe Some(0.0)
    result.line shouldBe "keys clean.widget: 2 duplicated keys (allowed 0)"
  }

  it should "treat two rows with the same empty key column as duplicates" in {
    val rows = Seq(Widget(1L, "bolt", None), Widget(1L, "bolt", None), Widget(2L, "nut", Some(1.0))).toDF()
    only(Checks.keys(run, "clean.widget", rows, Seq("id", "weight"))).observed shouldBe Some(1.0)
  }

  it should "fail when a key column is not in the table" in {
    val result = only(Checks.keys(run, "clean.widget", widgets.toDF(), Seq("id", "serial")))
    result.status shouldBe CheckResult.Fail
    result.message shouldBe "key columns not in the table: serial"
  }

  it should "be skipped when no key columns are configured" in {
    only(Checks.keys(run, "clean.widget", widgets.toDF(), Nil)).status shouldBe CheckResult.Skipped
  }

  // ---- extraction

  behavior of "Checks.extraction"

  private val extractionLimits = ExtractionLimits(tolerance = 0.0, minPrecision = 0.0, minRecall = 0.0)

  private def score(precision: Double, recall: Double, regressed: Boolean, time: String): Score =
    Score(precision, recall, regressed, Timestamp.valueOf(time))

  /** Shaped like the real table: the four columns the check reads, among others. */
  private def scoreTable(scores: Score*) =
    scores.toDF().withColumn("extractorVersion", col("scoredAt").cast("string"))

  it should "pass when the newest score is not below the last accepted" in {
    val scores = scoreTable(
      score(0.90, 0.78, regressed = false, "2026-11-01 00:00:00"),
      score(0.92, 0.78, regressed = false, "2026-12-01 00:00:00")
    )
    val results = Checks.extraction(run, Some(scores), extractionLimits)
    results.map(r => (r.target, r.status, r.observed, r.threshold)) shouldBe Seq(
      ("extraction_score.precision", CheckResult.Pass, Some(0.92), Some(0.90)),
      ("extraction_score.recall", CheckResult.Pass, Some(0.78), Some(0.78))
    )
  }

  it should "fail when recall is below the last accepted" in {
    val scores = scoreTable(
      score(0.90, 0.78, regressed = false, "2026-11-01 00:00:00"),
      score(0.95, 0.70, regressed = true, "2026-12-01 00:00:00")
    )
    val failed = only(Checks.extraction(run, Some(scores), extractionLimits).filter(_.failed))
    failed.observed shouldBe Some(0.70)
    failed.threshold shouldBe Some(0.78)
    failed.line shouldBe
      "extraction extraction_score.recall: recall 0.7 is below 0.78 (last accepted 0.78, tolerance 0)"
  }

  it should "allow a fall within the tolerance" in {
    val scores = scoreTable(
      score(0.90, 0.78, regressed = false, "2026-11-01 00:00:00"),
      score(0.90, 0.75, regressed = true, "2026-12-01 00:00:00")
    )
    Checks
      .extraction(run, Some(scores), extractionLimits.copy(tolerance = 0.05))
      .filter(_.failed) shouldBe empty
  }

  it should "compare with the newest earlier score that was accepted, not with a regressed one" in {
    val scores = Seq(
      score(0.90, 0.80, regressed = false, "2026-10-01 00:00:00"),
      score(0.90, 0.60, regressed = true, "2026-11-01 00:00:00"),
      score(0.90, 0.70, regressed = true, "2026-12-01 00:00:00")
    )
    val failed = only(Checks.extractionOf(run, scores, extractionLimits).filter(_.failed))
    failed.target shouldBe "extraction_score.recall"
    failed.threshold shouldBe Some(0.80)
  }

  it should "use the floors when no earlier score was accepted" in {
    val first = Seq(score(0.85, 0.70, regressed = false, "2026-12-01 00:00:00"))
    Checks.extractionOf(run, first, extractionLimits).map(_.status) shouldBe
      Seq(CheckResult.Pass, CheckResult.Pass)
    val floors = extractionLimits.copy(minPrecision = 0.90, minRecall = 0.75, tolerance = 0.5)
    val results = Checks.extractionOf(run, first, floors)
    results.map(_.status) shouldBe Seq(CheckResult.Fail, CheckResult.Fail)
    // the tolerance does not lower a floor
    results.map(_.threshold) shouldBe Seq(Some(0.90), Some(0.75))
  }

  it should "be skipped when there is no table or no score" in {
    only(Checks.extraction(run, None, extractionLimits)).status shouldBe CheckResult.Skipped
    val result = only(Checks.extraction(run, Some(scoreTable()), extractionLimits))
    result.status shouldBe CheckResult.Skipped
    result.target shouldBe "extraction_score"
  }

  it should "fail when the table lacks a column it reads" in {
    val scores = scoreTable(score(0.90, 0.78, regressed = false, "2026-11-01 00:00:00")).drop("regressed")
    val result = only(Checks.extraction(run, Some(scores), extractionLimits))
    result.status shouldBe CheckResult.Fail
    result.message shouldBe "columns not in extraction_score: regressed"
  }

  // ---- table specs

  behavior of "TableCheck"

  it should "give a spec the case class's columns and the given keys" in {
    val check = TableCheck[Widget]
    check.expectedSchema.fieldNames.toSeq shouldBe Seq("id", "name", "weight")
    check.expectedSchema shouldBe widgetSchema
    check.keys shouldBe Seq("id")

    val spec = TableSpec.of[Part]("results.Part")
    spec.table shouldBe "results.Part"
    spec.keys shouldBe Seq("widgetId", "position")
    spec.expectedSchema.map(_.fieldNames.toSeq) shouldBe Right(Seq("widgetId", "position", "tags"))
    spec.expectedSchema shouldBe Right(Encoders.product[Part].schema)
  }

  behavior of "TableSpec.schemaOf"

  it should "find the schema of a case class from its name, equal to the typed one" in {
    TableSpec.schemaOf("medsignal.quality.Widget") shouldBe Right(widgetSchema)
    TableSpec.schemaOf("medsignal.quality.Part") shouldBe Right(Encoders.product[Part].schema)
    TableSpec.schemaOf("medsignal.common.RunMetric").map(_.fieldNames.toSeq) shouldBe Right(
      Seq(
        "runId",
        "stage",
        "cadence",
        "rowsIn",
        "rowsOut",
        "rowsRejected",
        "durationMs",
        "newestSourceDate",
        "recordedAt"
      )
    )
  }

  it should "say so when the class is not on the classpath" in {
    TableSpec.schemaOf("medsignal.clean.cases.NoSuchClass") shouldBe
      Left("class medsignal.clean.cases.NoSuchClass is not on the classpath")
  }

  it should "say so when the class is not a case class" in {
    TableSpec.schemaOf("medsignal.quality.AfterChecks").swap.getOrElse("") should startWith(
      "class medsignal.quality.AfterChecks has no table schema"
    )
  }
}
