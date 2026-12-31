package medsignal.incremental.faers

import java.nio.file.Paths

import medsignal.clean.casedetail.LargeJoins
import medsignal.clean.caseprofile.CaseProfileStage
import medsignal.clean.cases.{Case, CaseStage}
import medsignal.common.{
  Cadence,
  Delta,
  ManifestEntry,
  RunContext,
  RunManifest,
  Settings,
  Stage,
  StageResult,
  Tables
}
import medsignal.identity.{DrugIdentity, DrugXrefStage}
import medsignal.raw.faers.{
  FaersDeleted,
  FaersDemo,
  FaersDrug,
  FaersFileLoader,
  FaersRawStage,
  FaersSenderStage
}
import medsignal.signals.counts.EventCountsStage
import medsignal.signals.flags.PairFlagStage
import medsignal.signals.signal.SignalStage
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.col
import org.slf4j.LoggerFactory

/** What loading one quarter did.
  *
  * @param demoRows
  *   DEMO rows of the quarter
  * @param merged
  *   cases inserted or replaced in `clean.case`
  * @param replaced
  *   the merged cases that were already there
  * @param deleted
  *   cases removed because the quarter's deleted list names them
  * @param newStrings
  *   drug name strings first seen in this quarter
  * @param rejects
  *   lines rejected while parsing the quarter, and detail rows rejected while refreshing
  */
final case class QuarterOutcome(
    quarter: String,
    demoRows: Long,
    merged: Long,
    replaced: Long,
    deleted: Long,
    newStrings: Long,
    rejects: Long
)

/** Loads new FAERS quarters without reprocessing the old ones.
  *
  * On the quarterly cadence, for each downloaded quarter not yet handled, oldest first: parse it into its own
  * raw partitions (unless it is there already), merge its cases into `clean.case`, remove the cases its
  * deleted list names, resolve its new drug names, and replace the detail rows of the cases it changed. Then
  * the result tables are rebuilt in full from clean. A quarter is recorded as done after all of its writes,
  * so a run that fails part-way repeats the quarter; every step can be repeated safely.
  *
  * On the full cadence the stage does no work: it runs after the full rebuild and records the quarters that
  * rebuild covered, so that the next quarterly run does not handle them again.
  */
final class FaersIncrementalStage extends Stage {

  import FaersIncrementalStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  def run(ctx: RunContext): StageResult = ctx.cadence match {
    case Cadence.Full => recordBaseline(ctx.spark)
    case _            => LargeJoins(ctx.spark)(loadPending(ctx))
  }
}

object FaersIncrementalStage {

  val Name: String = "incremental.faers"

  private val log = LoggerFactory.getLogger(classOf[FaersIncrementalStage])

  /** The quarters in the raw tables. Empty before the first load. */
  def quartersInRaw(implicit spark: SparkSession): Set[String] = {
    import spark.implicits._
    val path = Tables.raw("faers_demo")
    if (!Delta.exists(path)) Set.empty
    else spark.read.format("delta").load(path).select(col("quarter")).distinct().as[String].collect().toSet
  }

  /** The zip checksum of each quarter, as I2 recorded it when it loaded the quarter into raw. */
  private def checksums(implicit spark: SparkSession): Map[String, String] = {
    import spark.implicits._
    Delta
      .readOrEmpty[ManifestEntry](Tables.ops("run_manifest"))
      .filter(col("source") === FaersFileLoader.Source)
      .collect()
      .sortBy(_.loadedAt.getTime)
      .map(e => e.unit -> e.checksum)
      .toMap
  }

  private def record(quarter: String)(implicit spark: SparkSession): Unit =
    RunManifest.record(Name, quarter, checksums.getOrElse(quarter, ""), Some(quarter))

  /** After a full rebuild: every quarter in raw is covered by it. */
  def recordBaseline(implicit spark: SparkSession): StageResult = {
    val covered = NewQuarters.baseline(quartersInRaw, RunManifest.loaded(Name))
    covered.foreach(record)
    if (covered.nonEmpty)
      log.info(s"$Name: ${covered.length} quarters covered by the full rebuild recorded as done")
    StageResult(0L, 0L, 0L)
  }

  /** The pending quarters, given what is on disk, in raw and done, and the run's as-of quarter. */
  def pendingQuarters(ctx: RunContext): Seq[String] = {
    implicit val spark: SparkSession = ctx.spark
    val downloaded = FaersRawStage.quartersOnDisk(Paths.get(Settings.rawDir(FaersFileLoader.Source))).toSet
    NewQuarters.upTo(
      ctx.asOfQuarter,
      NewQuarters.pending(downloaded, quartersInRaw, RunManifest.loaded(Name))
    )
  }

  def loadPending(ctx: RunContext): StageResult = loadQuarters(ctx, pendingQuarters(ctx)) match {
    case Nil =>
      log.info(s"$Name: no new quarters")
      StageResult(0L, 0L, 0L)
    case outcomes =>
      // the result aggregates are rebuilt in full from clean: cheap, and always right
      new FaersSenderStage().run(ctx)
      new CaseProfileStage().run(ctx)
      new EventCountsStage().run(ctx)
      new SignalStage().run(ctx)
      new PairFlagStage().run(ctx)
      StageResult(
        outcomes.map(_.demoRows).sum,
        outcomes.map(_.merged).sum,
        outcomes.map(_.rejects).sum,
        outcomes.lastOption.map(_.quarter)
      )
  }

  /** Loads the quarters one at a time, oldest first, without rebuilding the result tables. */
  def loadQuarters(ctx: RunContext, quarters: Seq[String]): List[QuarterOutcome] =
    quarters.sorted.toList.map { quarter =>
      val outcome = loadQuarter(ctx, quarter)
      log.info(s"$Name: $outcome")
      outcome
    }

  private def loadQuarter(ctx: RunContext, quarter: String): QuarterOutcome = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    // 1. raw: parsed once, never appended twice
    val parseRejects =
      if (quartersInRaw.contains(quarter)) 0L
      else FaersRawStage.load(ctx, Seq(quarter)).map(_.rejects).sum

    // 2. cases: S1's rules, applied to this quarter's rows and to every deleted list loaded so far
    val demo = Delta.read[FaersDemo](Tables.raw("faers_demo")).where(col("quarter") === quarter)
    val deleted =
      Delta.readOrEmpty[FaersDeleted](Tables.raw("faers_deleted")).where(col("quarter") <= quarter)
    val current = Delta.readOrEmpty[Case](CaseStage.path)
    // held fixed here: after the merge below, the same query would compare the cases with themselves
    val merged = CaseMerge.newer(CaseMerge.candidates(demo, deleted), current).localCheckpoint()
    val mergedCount = merged.count()
    val replaced = merged.join(current.select(col("caseid")), Seq("caseid"), "left_semi").count()
    val listed = deleted.where(col("quarter") === quarter).select(col("caseid")).distinct().localCheckpoint()
    val deletedCount = current.join(listed, Seq("caseid"), "left_semi").count()
    val demoRows = demo.count()

    CaseMerge.merge(merged, CaseStage.path)
    CaseMerge.deleteCases(CaseStage.path, listed)

    // 3. drug names first seen in this quarter
    val drug = Delta.read[FaersDrug](Tables.raw("faers_drug")).where(col("quarter") === quarter)
    val resolution = DrugIdentity.resolveNew(DrugXrefStage.faersCandidates(drug))

    // 4. detail rows of the cases this quarter changed
    val affected = merged.select(col("caseid")).union(listed)
    val detailRejects = CaseDetailRefresh.refresh(merged, affected, quarter, ctx.runId)

    record(quarter)
    QuarterOutcome(
      quarter,
      demoRows,
      mergedCount,
      replaced,
      deletedCount,
      resolution.newStrings,
      parseRejects + detailRejects
    )
  }
}
