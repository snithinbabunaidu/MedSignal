package medsignal.publish

import java.nio.file.{Files, Paths, StandardCopyOption}
import java.sql.{Date, Timestamp}

import medsignal.changes.{ChangeEvent, ChangeEventStage}
import medsignal.clean.labels.{LabelVersion, LabelVersionStage}
import medsignal.common.{Delta, RunMetric, SparkTestSession, Tables}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.labeltext.eval.{ExtractionScore, ExtractionScoreStage}
import medsignal.labeltext.labeled.{ExtractorVersion, LabeledReaction, LabeledReactionStage}
import medsignal.quality.CheckResult
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.results.drug.Drug
import medsignal.results.recall.{Recall, RecallResults}
import medsignal.signals.counts.{AdverseEventStat, EventCountsStage}
import medsignal.signals.signal.Signal
import org.scalatest.Suite

/** Small result tables for the publish tests: two formulary drugs (1 and 2) and one other drug (3). */
object PublishFixture {

  private val day = Date.valueOf("2026-11-30")
  private val moment = Timestamp.valueOf("2026-12-01 10:00:00")

  val Formulary: Seq[FormularyDrug] = Seq(
    FormularyDrug("1", "metformin", "Antidiabetic", "test"),
    FormularyDrug("2", "warfarin", "Anticoagulant", "test")
  )

  val Drugs: Seq[Drug] = Seq(
    Drug("1", "metformin", Some("Antidiabetic"), onFormulary = true),
    Drug("2", "warfarin", Some("Anticoagulant"), onFormulary = true),
    Drug("3", "aspirin", None, onFormulary = false)
  )

  def signal(rxcui: String, term: String): Signal =
    Signal(
      rxcui,
      term,
      a = 10L,
      b = 90L,
      c = 100L,
      d = 9800L,
      prr = 2.5,
      chiSquare = 12.0,
      ror = 2.8,
      rorLower = 1.6,
      rorUpper = 4.9,
      seriousShare = 0.4,
      growth4q = 0.2,
      score = 1.1,
      firstFlaggedQuarter = Some("2020Q1"),
      indicationFlag = false,
      spikeFlag = false,
      labeledStatus = Signal.NoLabel,
      decidingSetId = None,
      decidingVersion = None,
      passage = None,
      sectionsSearched = Seq.empty,
      triageStatus = Signal.Open
    )

  val Passage: String = "Lactic acidosis has been reported."

  val Signals: Seq[Signal] = Seq(
    signal("1", "NAUSEA"),
    signal("1", "LACTIC ACIDOSIS").copy(
      labeledStatus = "labeled",
      decidingSetId = Some("s1"),
      decidingVersion = Some(2),
      passage = Some(Passage),
      sectionsSearched = Seq("34084-4", "43685-7")
    ),
    signal("2", "HAEMORRHAGE"),
    signal("2", "RASH")
  )

  /** The four signal pairs and one pair that is not a signal, two quarters each. */
  val Stats: Seq[AdverseEventStat] = for {
    (rxcui, term) <- Signals.map(s => (s.rxcui, s.term)) :+ (("1", "HEADACHE"))
    (quarter, cumulative) <- Seq(("2026Q2", 5L), ("2026Q3", 10L))
  } yield AdverseEventStat(rxcui, term, quarter, 5L, 2L, 1L, cumulative)

  /** `s1` is the reference label of drug 1, `s2` another label of it, `s3` the reference label of drug 3. */
  val LabelVersions: Seq[LabelVersion] = Seq(
    LabelVersion("s1", 1, "1", day, isBrand = true, isSingleIngredient = true, isReference = true),
    LabelVersion("s1", 2, "1", day, isBrand = true, isSingleIngredient = true, isReference = true),
    LabelVersion("s2", 1, "1", day, isBrand = false, isSingleIngredient = true, isReference = false),
    LabelVersion("s3", 1, "3", day, isBrand = true, isSingleIngredient = true, isReference = true)
  )

  private def reaction(setId: String, version: Int, term: String, extractor: String): LabeledReaction =
    LabeledReaction(setId, version, term, extractor, "34084-4", Passage, 0, Passage.length, negated = false)

  /** Only the first row is in scope: extractor version `current`, reference label, formulary drug. */
  def reactions(current: String): Seq[LabeledReaction] = Seq(
    reaction("s1", 2, "LACTIC ACIDOSIS", current),
    reaction("s1", 2, "LACTIC ACIDOSIS", "an-older-version"),
    reaction("s2", 1, "RASH", current),
    reaction("s3", 1, "BLEEDING", current)
  )

  private def recall(number: String, rxcui: Option[String], status: String, listed: Boolean): Recall =
    Recall(
      number,
      rxcui,
      "Class II",
      status,
      "Failed dissolution",
      "Tablets, 500 mg",
      "A Firm",
      Some(day),
      day,
      if (status == "Terminated") Some(day) else None,
      s"https://example.org/$number",
      onFormulary = listed
    )

  /** Two recalls of formulary drugs, one of another drug, one whose drug is not resolved. */
  val Recalls: Seq[Recall] = Seq(
    recall("D-001-2026", Some("1"), "Ongoing", listed = true),
    recall("D-002-2026", Some("2"), "Terminated", listed = true),
    recall("D-003-2026", Some("3"), "Ongoing", listed = false),
    recall("D-004-2026", None, "Ongoing", listed = false)
  )

  val Events: Seq[ChangeEvent] = Seq(
    ChangeEvent(day, ChangeEvent.NewSignal, "1|NAUSEA", Some("1"), None, Some("1.1")),
    ChangeEvent(day, ChangeEvent.RecallOpened, "D-004-2026", None, None, Some("Ongoing")),
    ChangeEvent(day, ChangeEvent.RecallOpened, "D-003-2026", Some("3"), None, Some("Ongoing"))
  )

  val Metrics: Seq[RunMetric] = Seq(
    RunMetric("run-1", "signals.signal", "full", 100L, 4L, 0L, 1234L, Some("2026Q3"), moment),
    RunMetric("run-1", "clean.case", "full", 10L, 10L, 0L, 99L, None, moment)
  )

  val Scores: Seq[ExtractionScore] = Seq(
    ExtractionScore(
      "v1",
      "abc",
      10,
      90L,
      10L,
      20L,
      0.9,
      0.82,
      12L,
      11L,
      0.92,
      regressed = false,
      moment,
      "run-1"
    )
  )

  val Checks: Seq[CheckResult] = Seq(
    CheckResult(
      "run-1",
      "keys",
      "clean.case",
      CheckResult.Pass,
      Some(0.0),
      Some(0.0),
      "0 duplicated keys",
      moment
    ),
    CheckResult("run-1", "freshness", "raw.faers", CheckResult.Skipped, None, None, "nothing to read", moment)
  )

  /** The rows each serving table holds after publishing the tables above. */
  val Expected: Map[String, Long] = Map(
    "drug" -> 2L,
    "signal" -> 4L,
    "adverse_event_stat" -> 8L,
    "labeled_reaction" -> 1L,
    "recall" -> 3L,
    "change_event" -> 2L,
    "run_metrics" -> 2L,
    "extraction_score" -> 1L,
    "check_result" -> 2L
  )
}

/** Writes the fixture's tables into the suite's data folder. */
trait PublishFixture extends SparkTestSession { self: Suite =>

  import PublishFixture._
  import spark.implicits._

  def writeSignals(signals: Seq[Signal]): Unit = Delta.overwrite(signals.toDS(), Tables.results("Signal"))

  /** The version the publisher computes: it depends on the synonym file `writeResults` puts in place. */
  def currentVersion: String = ExtractorVersion.current()

  def writeResults(): Unit = {
    Files.createDirectories(DictionaryLoader.synonymPath.getParent)
    Files.copy(
      Paths.get(resource("A1/reaction_synonyms.csv")),
      DictionaryLoader.synonymPath,
      StandardCopyOption.REPLACE_EXISTING
    )
    Delta.overwrite(Formulary.toDS(), Tables.raw("formulary"))
    Delta.overwrite(Drugs.toDS(), Tables.results("Drug"))
    writeSignals(Signals)
    Delta.overwrite(Stats.toDS(), EventCountsStage.StatsPath)
    Delta.overwrite(LabelVersions.toDS(), LabelVersionStage.path)
    Delta.overwrite(reactions(currentVersion).toDS(), LabeledReactionStage.path)
    Delta.overwrite(Recalls.toDS(), RecallResults.path)
    Delta.overwrite(Events.toDS(), ChangeEventStage.path)
    Delta.overwrite(Metrics.toDS(), Tables.ops("run_metrics"))
    Delta.overwrite(Scores.toDS(), ExtractionScoreStage.scorePath)
    Delta.overwrite(Checks.toDS(), Tables.ops("check_result"))
  }
}
