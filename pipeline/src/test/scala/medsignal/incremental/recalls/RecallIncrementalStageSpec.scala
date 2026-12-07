package medsignal.incremental.recalls

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.time.Instant

import scala.collection.mutable.ListBuffer

import medsignal.clean.recalls.{RecallClean, RecallStage}
import medsignal.common.{Cadence, Delta, RunManifest, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.identity.Overrides
import medsignal.raw.recalls.{Http, RecallJsonReader, RecallRaw}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.rxnorm.{RxNormIngredientMap, RxNormName}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** The tests run in order and share the tables, as the weekly runs of a pipeline do. */
class RecallIncrementalStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val notFound: Either[String, Array[Byte]] =
    Left("""HTTP 404: {"error": {"code": "NOT_FOUND", "message": "No matches found!"}}""")

  private def fixture(name: String): Array[Byte] = Files.readAllBytes(Paths.get(resource(s"C3/$name")))

  /** A fake openFDA that answers the refresh query with week 2 and records the URLs it was asked for. */
  private final class FakeOpenFda(answer: String => Either[String, Array[Byte]]) extends Http {
    val asked: ListBuffer[String] = ListBuffer.empty
    def get(url: String): Either[String, Array[Byte]] = {
      asked += url
      answer(url)
    }
  }

  private def stage(fake: Http): RecallIncrementalStage =
    new RecallIncrementalStage(() => fake, () => Instant.parse("2026-12-07T06:00:00Z"))

  private def cleanTable: Map[String, RecallClean] =
    Delta.read[RecallClean](RecallStage.path).collect().map(r => r.recallNumber -> r).toMap

  private def rawTable: Map[String, RecallRaw] =
    Delta.read[RecallRaw](Tables.raw("recall_raw")).collect().map(r => r.recall_number -> r).toMap

  /** Week 1 as a full run leaves it: raw, clean and the manifest of raw.recalls. */
  private lazy val week1: Unit = {
    Delta.overwrite(Seq(RxNormName("6809", "IN", "metformin", "RXNORM")).toDS(), Tables.raw("rxnorm_names"))
    Delta.overwrite(
      Seq(RxNormIngredientMap("6809", "6809", "IN")).toDS(),
      Tables.raw("rxnorm_ingredient_map")
    )
    Delta.overwrite(
      Seq(FormularyDrug("6809", "metformin", "Hospital common", "test")).toDS(),
      Tables.raw("formulary")
    )
    val overrides = dataDir.resolve("reference").resolve(Overrides.FileName)
    Files.createDirectories(overrides.getParent)
    Files.write(overrides, "rawName,rxcui,note\n".getBytes(UTF_8))
    val pull = RecallJsonReader.read(Seq(resource("C3/recalls_week1.json")), testContext())
    Delta.overwrite(pull.rows, Tables.raw("recall_raw"))
    RunManifest.record(RecallJsonReader.Source, "bulk", "", Some("20240918"))
    new RecallStage().run(testContext())
    ()
  }

  behavior of "RecallIncrementalStage"

  it should "do nothing without a previous full load and say to run full" in {
    val fake = new FakeOpenFda(_ => notFound)
    stage(fake).run(testContext(Cadence.Weekly)) shouldBe StageResult(0L, 0L, 0L)
    fake.asked shouldBe empty
  }

  it should "re-fetch the open recalls by number, even when their report date is old" in {
    week1
    cleanTable("D-0001-2024").status shouldBe "Ongoing"
    val fake = new FakeOpenFda(_ => Right(fixture("recalls_week2.json")))
    stage(fake).run(testContext(Cadence.Weekly))
    fake.asked should have length 1
    val url = fake.asked.head
    url should include("%22D-0001-2024%22")
    url should include("%22D-0003-2024%22")
    url should not include "D-0002-2024"
  }

  it should "capture a status change on a recall" in {
    rawTable("D-0001-2024").status shouldBe "Terminated"
    rawTable("D-0001-2024").termination_date shouldBe Some("20261201")
    rawTable should have size 3
    // clean.recall runs after this stage in a weekly run
    new RecallStage().run(testContext(Cadence.Weekly))
    val r1 = cleanTable("D-0001-2024")
    r1.status shouldBe "Terminated"
    r1.terminationDate shouldBe Some(java.sql.Date.valueOf("2026-12-01"))
    cleanTable should have size 3
  }

  it should "merge nothing when the answers are already in raw" in {
    val fake = new FakeOpenFda(_ => Right(fixture("recalls_week2.json")))
    stage(fake).run(testContext(Cadence.Weekly)).rowsOut shouldBe 0L
    // D-0001-2024 is closed now and is not asked for again
    fake.asked.head should not include "D-0001-2024"
  }

  it should "treat an answer of no matches as nothing returned" in {
    val fake = new FakeOpenFda(_ => notFound)
    stage(fake).run(testContext(Cadence.Weekly)) shouldBe StageResult(0L, 0L, 0L)
  }

  it should "be registered as incremental.recalls for the weekly run, after raw.recalls" in {
    StageRunner.load("incremental.recalls").map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Weekly))
  }
}
