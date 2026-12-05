package medsignal.labeltext.labeled

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, StandardOpenOption}

import io.delta.tables.DeltaTable
import medsignal.clean.labels.LabelVersion
import medsignal.common.{Cadence, Delta, RunManifest, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.raw.labels.LabelSection
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** The tests run in order and share one data folder. */
class LabeledReactionStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def run(): StageResult =
    StageRunner.load("labeltext.extract").map(_.run(testContext(Cadence.Daily))).fold(m => fail(m), identity)

  private def table: Set[LabeledReaction] =
    Delta.read[LabeledReaction](LabeledReactionStage.path).collect().toSet

  private def units: Set[String] = RunManifest.loaded(LabeledReactionStage.Source)

  private lazy val first: StageResult = {
    L5Fixture.seed(resource)
    run()
  }

  behavior of "LabeledReactionStage"

  it should "extract every label version on the first run" in {
    first shouldBe StageResult(7L, 8L, 0L)
    val v = ExtractorVersion.current()
    units shouldBe Set("set-a", "set-b", "set-c", "set-d").map(s => s"$s:1:$v")
    table.map(_.extractorVersion) shouldBe Set(v)
  }

  it should "do nothing on a second run" in {
    first
    val before = table
    run() shouldBe StageResult(0L, 0L, 0L)
    table shouldBe before
  }

  it should "not re-read a label with no matches" in {
    first
    table.map(_.setId) should not contain "set-d"
    units should contain(s"set-d:1:${ExtractorVersion.current()}")
    run() shouldBe StageResult(0L, 0L, 0L)
  }

  it should "extract a new label version alone" in {
    first
    val v = ExtractorVersion.current()
    val before = units
    Delta.append(
      Seq(
        LabelSection(
          "set-c",
          2,
          "20250101",
          "Label set-c",
          Seq("METFORMIN"),
          false,
          "34084-4",
          None,
          "Nausea and rash."
        )
      )
        .toDS(),
      Tables.raw("label_section")
    )
    Delta.append(
      Seq(LabelVersion("set-c", 2, "6809", java.sql.Date.valueOf("2025-01-01"), false, true, false)).toDS(),
      Tables.clean("label_version")
    )
    run() shouldBe StageResult(1L, 2L, 0L)
    units -- before shouldBe Set(s"set-c:2:$v")
  }

  it should "re-run extraction after a rule change and leave FAERS tables untouched" in {
    first
    val old = ExtractorVersion.current()
    val oldRows = table
    val caseReactionVersion = DeltaTable.forPath(spark, Tables.clean("case_reaction")).history().count()
    Files.write(
      DictionaryLoader.synonymPath,
      "feeling sick,NAUSEA\n".getBytes(UTF_8),
      StandardOpenOption.APPEND
    )
    val v = ExtractorVersion.current()
    v should not be old
    val result = run()
    result.rowsOut should be > 0L
    val after = table
    oldRows.subsetOf(after) shouldBe true
    after.filter(_.extractorVersion == v).map(_.setId) shouldBe Set("set-a", "set-b", "set-c")
    DeltaTable.forPath(spark, Tables.clean("case_reaction")).history().count() shouldBe caseReactionVersion
    L5Fixture.installSynonyms(resource)
  }
}
