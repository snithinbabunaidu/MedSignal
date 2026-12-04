package medsignal.results.recall

import java.sql.Date

import medsignal.clean.recalls.RecallClean
import medsignal.common.{Cadence, Delta, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RecallResultsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def clean(number: String, rxcui: Option[String]): RecallClean =
    RecallClean(
      number,
      rxcui,
      "Class II",
      "Ongoing",
      "reason",
      "product",
      "firm",
      None,
      Date.valueOf("2024-01-15"),
      None,
      s"url-$number"
    )

  private val rows = Seq(
    clean("D-1", Some("1373458")), // on the formulary
    clean("D-2", Some("6809")), // resolved, not on the formulary
    clean("D-3", None) // unresolved
  )

  private lazy val seeded: Unit = {
    Delta.overwrite(rows.toDS(), Tables.clean("recall"))
    Delta.overwrite(
      Seq(FormularyDrug("1373458", "canagliflozin", "SGLT2 inhibitor", "test")).toDS(),
      Tables.raw("formulary")
    )
  }

  private def table: Array[Recall] = Delta.read[Recall](RecallResults.path).collect()

  private def run(): Either[String, StageResult] =
    StageRunner.load("results.recall").map(_.run(testContext(Cadence.Weekly)))

  behavior of "RecallResultsStage"

  it should "flag a recall for a formulary drug" in {
    seeded
    run() shouldBe Right(StageResult(3L, 3L, 0L))
    table.find(_.recallNumber == "D-1").map(_.onFormulary) shouldBe Some(true)
    table.find(_.recallNumber == "D-2").map(_.onFormulary) shouldBe Some(false)
  }

  it should "keep an unresolved recall and not flag it" in {
    seeded
    run()
    table.find(_.recallNumber == "D-3").map(r => (r.rxcui, r.onFormulary)) shouldBe Some((None, false))
  }

  it should "keep the key unique and change nothing on a re-run" in {
    seeded
    run()
    val before = table.toSet
    run() shouldBe Right(StageResult(3L, 3L, 0L))
    table.toSet shouldBe before
    table.map(_.recallNumber).distinct should have length 3L
  }

  it should "carry every clean column through" in {
    seeded
    run()
    table.find(_.recallNumber == "D-2").map(_.sourceUrl) shouldBe Some("url-D-2")
  }

  it should "be registered for the weekly and full cadences" in {
    StageRunner.load("results.recall").map(_.cadences) shouldBe Right(
      Set[Cadence](Cadence.Weekly, Cadence.Full)
    )
  }
}
