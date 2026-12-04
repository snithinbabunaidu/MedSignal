package medsignal.raw.labels

import java.nio.file.{Files, Path, Paths, StandardOpenOption}
import java.util.Comparator

import scala.util.Using

import medsignal.common.{
  Cadence,
  Delta,
  Reject,
  RunContext,
  RunManifest,
  RunMetric,
  SparkTestSession,
  StageResult,
  StageRunner,
  Tables
}
import org.apache.spark.sql.Encoders
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LabelRawStageSpec extends AnyFlatSpec with Matchers with SparkTestSession with BeforeAndAfterEach {

  import spark.implicits._

  private val clean = "sections-20260101-000000.jsonl"
  private val broken = "sections-20260102-000000.jsonl"
  private val rejectsFile = "rejects.jsonl"
  private def folder: Path = dataDir.resolve("interchange").resolve("labels")

  /** Every test starts with no tables and only the schema file. */
  override protected def beforeEach(): Unit = {
    super.beforeEach()
    if (Files.exists(dataDir))
      Using.resource(Files.walk(dataDir))(
        _.sorted(Comparator.reverseOrder[Path]()).filter(p => p != dataDir).forEach(p => Files.delete(p))
      )
    install("label_section.ddl")
  }

  private def install(names: String*): Unit = {
    Files.createDirectories(folder)
    names.foreach(n => Files.copy(Paths.get(resource(s"I6/interchange/labels/$n")), folder.resolve(n)))
  }

  private def daily(): RunContext = testContext(Cadence.Daily)
  private def run(ctx: RunContext): StageResult = new LabelRawStage().run(ctx)
  private def table: Seq[LabelSection] =
    Delta.read[LabelSection](Tables.raw("label_section")).collect().toSeq.sortBy(_.toString)
  private def rejects(ctx: RunContext): Seq[Reject] =
    Delta.readOrEmpty[Reject](Tables.ops("rejects")).filter(_.runId == ctx.runId).collect().toSeq

  behavior of "LabelRawStage"

  it should "load as many rows as a clean file has lines" in {
    install(clean)
    run(testContext()) shouldBe StageResult(6L, 6L, 0L)
    table should have size 6
  }

  it should "make a broken JSON line one reject with its line number" in {
    install(broken)
    val ctx = testContext()
    run(ctx) shouldBe StageResult(4L, 3L, 1L)
    rejects(ctx).map(r => (r.source, r.file, r.line, r.reason)) shouldBe
      Seq(("labels", broken, 3L, "bad json line"))
    rejects(ctx).head.raw should startWith("{\"setId\":\"broken\"")
  }

  it should "reject a line without a required field, not fail" in {
    Files.writeString(folder.resolve(clean), "{\"setId\":\"a\",\"version\":1}\n\n[]\n")
    run(testContext()) shouldBe StageResult(3L, 0L, 3L)
  }

  it should "account for every line of every file" in {
    install(clean, broken)
    val result = run(testContext())
    result.rowsIn shouldBe 10L
    result.rowsOut + result.rowsRejected shouldBe result.rowsIn
  }

  it should "copy the entries of rejects.jsonl with source labels" in {
    install(clean, rejectsFile)
    val ctx = testContext()
    run(ctx)
    rejects(ctx).map(r => (r.source, r.file, r.line, r.raw, r.reason)).toSet shouldBe Set(
      ("labels", "set-1/1.xml", 0L, "<document/>", "no wanted section"),
      ("labels", "set-2/1.xml", 0L, "<document/>", "no wanted section")
    )
    RunManifest.watermark("labels.rejects") shouldBe Some("0000000002")
    RunManifest.loaded("labels.rejects") shouldBe Set("rejects.jsonl@2")
  }

  it should "load nothing on a second Daily run" in {
    install(clean, rejectsFile)
    run(daily())
    val second = daily()
    run(second) shouldBe StageResult(0L, 0L, 0L)
    table should have size 6
    rejects(second) shouldBe empty
  }

  it should "copy only the lines added to rejects.jsonl since the last Daily run" in {
    install(clean, rejectsFile)
    run(daily())
    Files.writeString(
      folder.resolve(rejectsFile),
      "{\"file\":\"set-3/1.xml\",\"reason\":\"missing setId\",\"raw\":\"x\"}\nnot json\n",
      StandardOpenOption.APPEND
    )
    val second = daily()
    run(second)
    rejects(second).map(r => (r.file, r.line, r.reason)).toSet shouldBe
      Set(("set-3/1.xml", 0L, "missing setId"), (rejectsFile, 4L, "bad json line"))
    RunManifest.watermark("labels.rejects") shouldBe Some("0000000004")
  }

  it should "return its counts, and StageRunner.run record one raw.labels metrics row" in {
    install(broken)
    val stage = StageRunner.load("raw.labels").fold(m => fail(m), identity)
    StageRunner.run(stage, testContext()) shouldBe StageResult(4L, 3L, 1L)
    Delta
      .read[RunMetric](Tables.ops("run_metrics"))
      .collect()
      .map(m => (m.stage, m.rowsIn, m.rowsOut, m.rowsRejected)) shouldBe Array(("raw.labels", 4L, 3L, 1L))
  }

  it should "append a new sections file without touching earlier rows" in {
    install(clean)
    run(daily())
    val before = table
    install(broken)
    run(daily()) shouldBe StageResult(4L, 3L, 1L)
    table should have size 9
    table should contain allElementsOf before
    RunManifest.loaded("labels") shouldBe Set(clean, broken)
    RunManifest.watermark("labels") shouldBe Some("20260102-000000")
  }

  it should "give the same rows in a Full rebuild as in two Daily runs" in {
    install(clean)
    run(daily())
    install(broken)
    run(daily())
    val twoRuns = table
    run(testContext())
    table shouldBe twoRuns
  }

  it should "give the table the schema of the case class" in {
    install(clean)
    run(testContext())
    val schema = spark.read.format("delta").load(Tables.raw("label_section")).schema
    schema.map(f => (f.name, f.dataType.simpleString)) shouldBe
      Encoders.product[LabelSection].schema.map(f => (f.name, f.dataType.simpleString))
  }

  it should "round-trip activeIngredients as a sequence and sectionTitle as an option" in {
    Files.writeString(
      folder.resolve(clean),
      """{"setId":"a","version":1,"effectiveDate":"d","title":"t","activeIngredients":["X","Y"],"isBrand":true,"loinc":"c","sectionTitle":null,"text":"z"}
        |{"setId":"b","version":1,"effectiveDate":"d","title":"t","activeIngredients":null,"isBrand":true,"loinc":"c","sectionTitle":"S","text":"z"}
        |""".stripMargin
    )
    run(testContext())
    table.map(r => (r.activeIngredients, r.sectionTitle)).toSet shouldBe
      Set((Seq("X", "Y"), None), (Seq.empty[String], Some("S")))
  }
}
