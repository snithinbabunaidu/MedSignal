package medsignal.raw.recalls

import java.time.Instant

import medsignal.common.{
  Cadence,
  Delta,
  Reject,
  RunManifest,
  SparkTestSession,
  StageResult,
  StageRunner,
  Tables
}
import org.apache.spark.sql.Encoders
import org.apache.spark.sql.types.{ArrayType, StructType}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The tests run in order and share the table, as the runs of a pipeline do. */
class RecallRawStageSpec extends AnyFlatSpec with Matchers with SparkTestSession {

  import FakeOpenFda._
  import spark.implicits._

  private val bulkOnly: PartialFunction[String, Either[String, Array[Byte]]] = {
    case u if u.endsWith("download.json") => Right(fixture("download.json"))
    case u if u.endsWith(".json.zip")     => Right(zip(fixture("bulk.json")))
    case _                                => noMatches
  }

  private val update: PartialFunction[String, Either[String, Array[Byte]]] = {
    case u if isDates(u) && u.contains("skip=0") => Right(fixture("api_page1.json"))
    case u if isDates(u)                         => Right(fixture("api_page2.json"))
    case u if isOpen(u)                          => noMatches
  }

  private def stage(answer: PartialFunction[String, Either[String, Array[Byte]]]): RecallRawStage =
    new RecallRawStage(() => http(answer), () => Instant.parse("2026-12-03T12:00:00Z"))

  private def table: Map[String, RecallRaw] =
    Delta.read[RecallRaw](Tables.raw("recall_raw")).collect().map(r => r.recall_number -> r).toMap

  private def rowCount: Long = Delta.read[RecallRaw](Tables.raw("recall_raw")).count()

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    // two records a page, as in the fixtures
    System.setProperty("medsignal.recalls.pageLimit", "2")
    com.typesafe.config.ConfigFactory.invalidateCaches()
  }

  override protected def afterAll(): Unit = {
    System.clearProperty("medsignal.recalls.pageLimit")
    super.afterAll()
  }

  behavior of "RecallRawStage"

  it should "load the bulk records on a full run" in {
    stage(bulkOnly).run(testContext()) shouldBe StageResult(6L, 5L, 1L, Some("20240710"))
    rowCount shouldBe 5L
    Delta.read[Reject](Tables.ops("rejects")).count() shouldBe 1L
    RunManifest.loaded("recalls") shouldBe Set("drug-enforcement-0001-of-0001.json 2026-11-25")
  }

  it should "take the greatest report_date as the watermark" in {
    RunManifest.watermark("recalls") shouldBe Some("20240710")
  }

  it should "update a recall and insert new ones on a weekly run, one row per recall_number" in {
    table("D-0572-2024").status shouldBe "Ongoing"
    stage(update).run(testContext(Cadence.Weekly)) shouldBe StageResult(4L, 4L, 0L, Some("20261125"))
    table("D-0572-2024").status shouldBe "Terminated"
    table("D-0572-2024").termination_date shouldBe Some("20261120")
    table.keySet should contain("D-0038-2025")
    rowCount shouldBe 8L
    table should have size 8
    RunManifest.watermark("recalls") shouldBe Some("20261125")
  }

  it should "change nothing on a second weekly run with no new data" in {
    val before = table
    stage(update).run(testContext(Cadence.Weekly)) shouldBe StageResult(0L, 0L, 0L)
    table shouldBe before
  }

  it should "prefer the API copy to the bulk copy in a full run" in {
    stage(update.orElse(bulkOnly)).run(testContext())
    table("D-0572-2024").status shouldBe "Terminated"
    rowCount shouldBe 8L
  }

  it should "fail when openFDA does not answer" in {
    val down: PartialFunction[String, Either[String, Array[Byte]]] = { case _ => Left("HTTP 503: down") }
    an[IllegalStateException] should be thrownBy stage(down).run(testContext(Cadence.Weekly))
  }

  it should "give the table the schema of RecallRaw" in {
    def shape(s: StructType) = s.fields.toSeq.map { f =>
      f.name -> (f.dataType match {
        case ArrayType(e, _) => s"array<${e.simpleString}>"
        case t               => t.simpleString
      })
    }
    shape(spark.read.format("delta").load(Tables.raw("recall_raw")).schema) shouldBe
      shape(Encoders.product[RecallRaw].schema)
  }

  it should "add the code text columns to an older table and fill them from the bulk file" in {
    val path = Tables.raw("recall_raw")
    val filled = table.values.count(_.code_info.isDefined)
    filled should be > 0
    spark.read
      .format("delta")
      .load(path)
      .drop(RecallRaw.codeText: _*)
      .write
      .format("delta")
      .mode("overwrite")
      .option("overwriteSchema", "true")
      .save(path)
    stage(update.orElse(bulkOnly)).run(testContext(Cadence.Weekly))
    table.values.count(_.code_info.isDefined) shouldBe filled
    rowCount shouldBe 8L
  }

  it should "compare the table with the total at the source" in {
    val client = OpenFdaClient.fromSettings(http(update), "count")
    RecallCountCheck.run(client) shouldBe Right(RecallCount("20240103", "20261125", 8L, 4L, 2L))
  }

  it should "be registered under its name" in {
    StageRunner.load("raw.recalls").map(_.name) shouldBe Right("raw.recalls")
  }
}
