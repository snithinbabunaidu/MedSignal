package medsignal.raw.trials

import java.nio.file.{Files, Paths}
import java.time.Instant

import medsignal.common.{
  Delta,
  Reject,
  RunManifest,
  RunMetric,
  SparkTestSession,
  StageResult,
  StageRunner,
  Tables
}
import medsignal.raw.recalls.Http
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The tests run in order and share the tables. */
class TrialsRawStageSpec extends AnyFlatSpec with Matchers with SparkTestSession {

  import spark.implicits._

  private val fake: Http = new Http {
    def get(url: String): Either[String, Array[Byte]] = {
      val page =
        if (url.contains("query.intr=montelukast")) "88249/page-1.json"
        else if (url.endsWith("pageToken=TOKEN2")) "40575/page-2.json"
        else "40575/page-1.json"
      Right(Files.readAllBytes(Paths.get(resource(s"I9/raw/$page"))))
    }
  }

  private val stage = new TrialsRawStage(() => fake, () => Instant.parse("2026-12-03T12:00:00Z"))

  private def rowCount: Long = Delta.read[TrialAdverseEvent](Tables.raw("trial_adverse_event")).count()

  behavior of "TrialsRawStage"

  it should "fail with a message naming raw.formulary when that is missing or empty" in {
    val error = the[IllegalStateException] thrownBy stage.run(testContext())
    error.getMessage shouldBe "raw.formulary is empty; run raw.formulary first"
    Delta.overwrite(Seq.empty[FormularyDrug].toDS(), Tables.raw("formulary"))
    an[IllegalStateException] should be thrownBy stage.run(testContext())
  }

  it should "populate the table, return its counts and not write run_metrics itself" in {
    Delta.overwrite(
      Seq(
        FormularyDrug("40575", "zileuton", "Asthma and allergy", "a"),
        FormularyDrug("88249", "montelukast", "Asthma and allergy", "b")
      ).toDS(),
      Tables.raw("formulary")
    )
    stage.run(testContext()) shouldBe StageResult(30L, 28L, 2L)
    rowCount shouldBe 28L
    Delta.read[Reject](Tables.ops("rejects")).count() shouldBe 2L
    Delta.readOrEmpty[RunMetric](Tables.ops("run_metrics")).count() shouldBe 0L
    RunManifest.loaded("trials") shouldBe Set("20261203")
    RunManifest.watermark("trials") shouldBe Some("20261203")
  }

  it should "give the same row count when run again" in {
    stage.run(testContext()) shouldBe StageResult(30L, 28L, 2L)
    rowCount shouldBe 28L
  }

  it should "give the table the schema of TrialAdverseEvent" in {
    spark.read
      .format("delta")
      .load(Tables.raw("trial_adverse_event"))
      .schema
      .map(f => (f.name, f.dataType)) shouldBe
      Encoders.product[TrialAdverseEvent].schema.map(f => (f.name, f.dataType))
  }

  it should "be registered under the name raw.trials" in {
    StageRunner.load("raw.trials").map(_.name) shouldBe Right("raw.trials")
  }
}
