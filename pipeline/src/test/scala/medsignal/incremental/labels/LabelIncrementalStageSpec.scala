package medsignal.incremental.labels

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardCopyOption}

import medsignal.clean.labels.LabelVersion
import medsignal.common.{Cadence, Delta, RunManifest, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.identity.Overrides
import medsignal.labeltext.labeled.{ExtractorVersion, L5Fixture, LabeledReaction, LabeledReactionStage}
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.rxnorm.{RxNormIngredientMap, RxNormName}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** The daily label chain, from the files the labels module writes to the extracted reactions: `raw.labels`
  * (I6), `clean.label_version` (S4) and `labeltext.extract` (L5), in the order the orchestrator runs them.
  * The three stages already load only what is new, so C3 adds no label stage of its own (docs/results/C3.md).
  * The tests run in order and share the tables, as the daily runs of a pipeline do.
  */
class LabelIncrementalStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val dailyChain = Seq("raw.labels", "clean.label_version", "labeltext.extract")

  private def runDay(): Seq[StageResult] =
    dailyChain.map(name =>
      StageRunner.load(name).map(_.run(testContext(Cadence.Daily))).fold(m => fail(m), identity)
    )

  private def interchange: Path = dataDir.resolve("interchange").resolve("labels")

  private def deliver(fixture: String, as: String): Unit = {
    Files.createDirectories(interchange)
    Files.copy(
      Paths.get(resource(s"C3/$fixture")),
      interchange.resolve(as),
      StandardCopyOption.REPLACE_EXISTING
    )
  }

  private def extracted: Set[String] = RunManifest.loaded(LabeledReactionStage.Source)

  private def reactions: Seq[LabeledReaction] =
    Delta.read[LabeledReaction](LabeledReactionStage.path).collect().toSeq

  private def versions: Seq[LabelVersion] =
    Delta.read[LabelVersion](Tables.clean("label_version")).collect().toSeq

  private lazy val day1: Seq[StageResult] = {
    Delta.overwrite(
      Seq(
        RxNormName("6809", "IN", "metformin", "RXNORM"),
        RxNormName("1373458", "IN", "canagliflozin", "RXNORM")
      ).toDS(),
      Tables.raw("rxnorm_names")
    )
    Delta.overwrite(
      Seq(RxNormIngredientMap("6809", "6809", "IN"), RxNormIngredientMap("1373458", "1373458", "IN")).toDS(),
      Tables.raw("rxnorm_ingredient_map")
    )
    Delta.overwrite(
      Seq(
        FormularyDrug("6809", "metformin", "Hospital common", "test"),
        FormularyDrug("1373458", "canagliflozin", "SGLT2 inhibitor", "test")
      ).toDS(),
      Tables.raw("formulary")
    )
    val overrides = dataDir.resolve("reference").resolve(Overrides.FileName)
    Files.createDirectories(overrides.getParent)
    Files.write(overrides, "rawName,rxcui,note\n".getBytes(UTF_8))
    Delta.overwrite(L5Fixture.reactions(resource), Tables.clean("case_reaction"))
    L5Fixture.installSynonyms(resource)
    deliver("label_section.ddl", "label_section.ddl")
    deliver("labels_day1.jsonl", "sections-20261206-060000.jsonl")
    runDay()
  }

  behavior of "the daily label chain"

  it should "load and extract every version of the first day" in {
    day1.head.rowsOut shouldBe 5L
    val v = ExtractorVersion.current()
    extracted shouldBe Set(s"set-a:1:$v", s"set-b:1:$v")
  }

  it should "do nothing on a second run with the same files" in {
    day1
    val before = reactions.toSet
    runDay().map(_.rowsOut) shouldBe Seq(0L, 2L, 0L) // clean.label_version rebuilds its two rows in full
    reactions.toSet shouldBe before
    Delta.read[LabelSection](Tables.raw("label_section")).count() shouldBe 5L
  }

  it should "trigger extraction for a new label version only" in {
    day1
    val v = ExtractorVersion.current()
    val before = extracted
    val otherLabel = reactions.filter(_.setId == "set-b").toSet
    deliver("labels_day2.jsonl", "sections-20261207-060000.jsonl")
    val Seq(raw, _, extract) = runDay()
    raw.rowsOut shouldBe 3L
    extract.rowsIn shouldBe 3L
    extracted -- before shouldBe Set(s"set-a:2:$v")
    reactions.filter(_.setId == "set-b").toSet shouldBe otherLabel
    reactions.filter(r => r.setId == "set-a" && r.version == 2).map(_.term) should contain("RASH")
  }

  // S4 marks every version of the chosen setId, so the flag is added to the new version, not moved;
  // labeltext.status then decides with the newest reference version
  it should "mark the new version of a reference label as reference" in {
    val reference = versions.filter(_.isReference).map(v => (v.setId, v.version)).toSet
    reference shouldBe Set(("set-a", 1), ("set-a", 2), ("set-b", 1))
  }
}
