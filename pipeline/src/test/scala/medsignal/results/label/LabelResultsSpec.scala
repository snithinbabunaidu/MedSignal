package medsignal.results.label

import java.sql.Date

import medsignal.clean.labels.LabelVersion
import medsignal.common.{Cadence, Delta, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.raw.labels.LabelSection
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class LabelResultsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def section(
      setId: String,
      version: Int,
      loinc: String,
      text: String,
      title: Option[String] = None
  ) =
    LabelSection(setId, version, "20240101", "t", Seq("METFORMIN"), true, loinc, title, text)

  private val versions = Seq(
    LabelVersion("s1", 1, "6809", Date.valueOf("2024-01-01"), true, true, true),
    LabelVersion("s1", 2, "6809", Date.valueOf("2024-02-01"), true, true, true),
    LabelVersion("s2", 1, "6809", Date.valueOf("2024-01-01"), false, true, false)
  )

  private val sections = Seq(
    section("s1", 1, "34084-4", "Nausea."),
    section("s1", 1, "34066-1", "Lactic acidosis."),
    section("s1", 2, "34084-4", "Vomiting.", Some("6.2 Postmarketing")),
    section("s1", 2, "34084-4", "Nausea.", Some("6.1 Clinical Trials")),
    section("s9", 1, "34084-4", "Not a known version.")
  )

  private lazy val seeded: Unit = {
    Delta.overwrite(versions.toDS(), Tables.clean("label_version"))
    Delta.overwrite(sections.toDS(), Tables.raw("label_section"))
  }

  private def run(): Either[String, StageResult] =
    StageRunner.load("results.label").map(_.run(testContext(Cadence.Daily)))

  private def table: Array[Label] = Delta.read[Label](LabelResults.path).collect()

  behavior of "LabelResultsStage"

  it should "give a label with two sections a two-entry map" in {
    seeded
    run() shouldBe Right(StageResult(3L, 3L, 0L))
    table.find(l => l.setId == "s1" && l.version == 1).map(_.sections) shouldBe Some(
      Map("34084-4" -> "Nausea.", "34066-1" -> "Lactic acidosis.")
    )
  }

  it should "join repeated codes with a blank line" in {
    seeded
    run()
    table.find(l => l.setId == "s1" && l.version == 2).map(_.sections) shouldBe Some(
      Map("34084-4" -> "Nausea.\n\nVomiting.")
    )
  }

  it should "keep a version with no sections, with an empty map" in {
    seeded
    run()
    table.find(_.setId == "s2").map(l => (l.sections, l.isReference)) shouldBe Some(
      (Map.empty[String, String], false)
    )
  }

  it should "keep the key unique and change nothing on a re-run" in {
    seeded
    run()
    val before = table.toSet
    run() shouldBe Right(StageResult(3L, 3L, 0L))
    table.toSet shouldBe before
    table.map(l => (l.setId, l.version)).distinct should have length 3L
  }
}
