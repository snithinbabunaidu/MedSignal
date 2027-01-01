package medsignal.signals.priority

import java.nio.file.{Files, Paths}
import java.util.Locale

import medsignal.common.{Cadence, Delta, RunContext, Settings, Stage, StageResult, Tables}
import medsignal.labeltext.labeled.LabeledStatus
import medsignal.signals.category.{TermCategory, TermCategoryStage}
import medsignal.signals.flags.{PairFlag, PairFlagStage}
import medsignal.signals.group.TermGroups
import medsignal.signals.signal.{Signal, SignalStage}
import medsignal.triage.{TriageDecision, TriageMergeStage, TriageStatus}
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{broadcast, coalesce, col, lit, max}
import org.slf4j.LoggerFactory

/** Puts the signals of `results.Signal` in tiers and picks the default review queue. It reads the label
  * status, so it runs after it, and the triage decisions, so it runs after `triage.merge`.
  *
  * The important medical events are read from `<dataDir>/reference/important_medical_events.csv` (one column,
  * `term`), which each pharmacy supplies: the published list is written in MedDRA terms, so it is not part of
  * this repository (`docs/results/Q5.md`). Without the file there is no tier 1.
  */
final class PriorityStage extends Stage {

  import PriorityStage._

  val name: String = Name

  val cadences: Set[Cadence] = Cadence.all.toSet

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    if (!Delta.exists(SignalStage.Path)) {
      log.info(s"$Name: results.Signal does not exist yet: nothing to rank")
      StageResult(0L, 0L, 0L)
    } else {
      val config = Settings.config.getConfig("medsignal.signals.priority")
      val settings = PrioritySettings(
        config.getDouble("seriousShare"),
        config.getDouble("rising"),
        config.getInt("perRelease")
      )
      val signals = Delta.read[Signal](SignalStage.Path)
      val categories = Delta.readOrEmpty[TermCategory](TermCategoryStage.Path).select(col("term"))
      val flags = Delta.readOrEmpty[PairFlag](PairFlagStage.Path).select(col("rxcui"), col("term"))
      val candidates = signals
        .filter(col("labeledStatus") =!= LabeledStatus.Labeled)
        .join(broadcast(categories), Seq("term"), "left_anti")
        .join(broadcast(flags), Seq("rxcui", "term"), "left_anti")
        .select(
          col("rxcui"),
          col("term"),
          coalesce(col("seriousShare"), lit(0.0)).as("seriousShare"),
          coalesce(col("growth4q"), lit(0.0)).as("growth4q"),
          col("firstFlaggedQuarter"),
          coalesce(col("score"), lit(0.0)).as("score"),
          col("a").as("cases")
        )
        .as[Candidate]
        .collect()
        .toSeq
      val latest = Option(signals.agg(max(col("firstFlaggedQuarter"))).as[String].head())
      val groups = TermGroups.load()
      val decided = TriageStatus
        .latest(Delta.readOrEmpty[TriageDecision](TriageMergeStage.Path))
        .collect()
        .map(d => (d.rxcui, d.term) -> Decided(d.decision, d.cases))
        .toMap
      val ranked = Priority.rank(candidates, important().map(groups.of), latest, settings, decided)
      Delta.overwrite(ranked.toDS().coalesce(1), Path)
      val queued = ranked.count(_.queued)
      log.info(
        s"$Name: ${ranked.length} candidates; tier 1: ${ranked.count(_.tier == 1)}, " +
          s"tier 2: ${ranked.count(_.tier == 2)}; $queued queued"
      )
      StageResult(candidates.length.toLong, ranked.length.toLong, 0L)
    }
  }
}

object PriorityStage {

  val Name: String = "signals.priority"

  val FileName: String = "important_medical_events.csv"

  def Path: String = Tables.results("Priority")

  private val log = LoggerFactory.getLogger(classOf[PriorityStage])

  /** The terms of the file, upper-cased; the header line is skipped. Empty without the file. */
  def important(): Set[String] = {
    val path = Paths.get(Settings.referenceDir, FileName)
    if (!Files.isRegularFile(path)) {
      log.warn(s"$Name: no $path: no signal is ranked as an important medical event")
      Set.empty
    } else {
      val source = scala.io.Source.fromFile(path.toFile, "UTF-8")
      try
        source
          .getLines()
          .drop(1)
          .map(_.trim.stripPrefix("\"").stripSuffix("\"").trim.toUpperCase(Locale.ROOT))
          .filter(_.nonEmpty)
          .toSet
      finally source.close()
    }
  }
}
