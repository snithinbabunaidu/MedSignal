package medsignal.labeltext.second

import java.nio.file.Path
import java.sql.Timestamp
import java.time.Instant

import scala.util.Try
import scala.util.control.NonFatal

import medsignal.clean.casedetail.CaseReaction
import medsignal.common.{Cadence, Delta, RunContext, Settings, Stage, StageResult, Tables}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.labeltext.eval.{CheckedSet, ExtractionScoreStage, Scorer}
import medsignal.labeltext.matcher.Trie
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.SparkSession
import org.slf4j.LoggerFactory

/** The settings of `medsignal.secondreader`; defaults are in `conf.d/E11.conf`. */
final case class ReaderSettings(
    enabled: Boolean,
    model: ReaderModel,
    effort: String,
    budgetUsd: Double,
    dir: Path,
    maxAttempts: Int,
    maxFailuresInARow: Int
)

object ReaderSettings {

  def load(): ReaderSettings = {
    val config = Settings.config
    val name = Settings.string("medsignal.secondreader.model", "sonnet")
    ReaderSettings(
      config.hasPath("medsignal.secondreader.enabled") &&
        config.getBoolean("medsignal.secondreader.enabled"),
      ReaderModel
        .byName(name)
        .getOrElse(throw new IllegalArgumentException(s"medsignal.secondreader.model: unknown model $name")),
      Settings.string("medsignal.secondreader.effort", "low"),
      SecondReaderEval.budgetUsd,
      SecondReaderEval.dir,
      Settings.int("medsignal.secondreader.maxAttempts", 3),
      Settings.int("medsignal.secondreader.maxFailuresInARow", 3)
    )
  }
}

/** The AI second reader on the reference labels of the formulary drugs. It changes no signal: it writes what
  * it found to `results.AiFinding` and what it read to `ops.ai_section_read`, both rebuilt from the saved
  * answers on every run, and the model's score on the checked sets to `ops.ai_score`.
  *
  * A section with a saved answer is never asked again. Requests are sent only when
  * `medsignal.secondreader.enabled` is true, an API key is set and the budget allows; otherwise the stage
  * still succeeds and records what it has not read. A failed or refused section is recorded and does not fail
  * the run.
  *
  * @param client
  *   made on the first request, and not at all when nothing is asked
  */
final class SecondReadStage(client: () => ModelClient, hasKey: () => Boolean) extends Stage {

  def this() = this(() => new AnthropicModelClient, () => SecondReadStage.keyIsSet)

  val name: String = SecondReadStage.Name

  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Full)

  private val log = LoggerFactory.getLogger(classOf[SecondReadStage])

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val settings = ReaderSettings.load()
    val (refs, sections) = ReferenceSections.load(ctx.runId)
    if (sections.isEmpty) {
      log.warn(s"$name: no section of a reference label; nothing to read")
      StageResult(0L, 0L, 0L)
    } else {
      val (dictionary, _) =
        DictionaryLoader.load(Delta.read[CaseReaction](Tables.clean("case_reaction")), ctx.runId)
      val ledger = new SpendLedger(settings.dir, settings.budgetUsd)
      val reader = new SecondReader(
        settings.model,
        settings.effort,
        client,
        new ResponseCache(settings.dir),
        ledger,
        Trie.build(dictionary.entries)
      )
      // without the ledger the budget cannot be kept, so nothing is sent
      val spentBefore = Try(ledger.spent).toOption
      val off =
        if (!settings.enabled) Some(SecondReading.CallsOff)
        else if (!hasKey()) Some(SecondReading.NoKey)
        else if (spentBefore.isEmpty) Some(SecondReading.NoLedger)
        else None
      val results = SecondReading.run(
        sections,
        reader,
        off,
        earlier(settings),
        settings.maxAttempts,
        settings.maxFailuresInARow
      )
      val rows = results.map(row(_, reader, ctx.runId))
      val findings = results.flatMap(finding(_, settings))
      Delta.overwrite(findings.toDS(), AiTables.findings)
      Delta.overwrite(rows.toDS(), AiTables.reads)
      report(refs.size, results, off)
      spentBefore.foreach { before =>
        val now = ledger.spent
        log.info(
          f"$name: spent $$${now - before}%.2f in this run, $$$now%.2f of $$${ledger.limitUsd}%.2f in all"
        )
      }
      score(settings, reader, ctx.runId)
      StageResult(sections.size.toLong, findings.size.toLong, 0L)
    }
  }

  /** Failed requests of earlier runs, by the key their answer would be saved under. */
  private def earlier(
      settings: ReaderSettings
  )(implicit spark: SparkSession): LabelSection => Option[SecondReading.Earlier] = {
    import spark.implicits._
    val before = Delta
      .readOrEmpty[AiSectionRead](AiTables.reads)
      .collect()
      .filter(r =>
        r.attempts > 0 && r.model == settings.model.id && r.effort == settings.effort &&
          r.promptVersion == Prompt.Version
      )
      .map(r => (r.setId, r.version, r.loinc, r.textHash) -> SecondReading.Earlier(r.attempts, r.reason))
      .toMap
    s => before.get((s.setId, s.version, s.loinc, CacheKey.hash(s.text)))
  }

  private def row(r: SecondReading.Section, reader: SecondReader, runId: String): AiSectionRead = {
    val k = reader.key(r.section)
    AiSectionRead(
      k.setId,
      k.version,
      k.loinc,
      k.textHash,
      k.model,
      k.effort,
      k.promptVersion,
      r.status,
      r.reason,
      r.reading.fold(0)(_.claims),
      r.reading.fold(0)(_.unsupported.size),
      r.reading.fold(Seq.empty[String])(_.unknownNames),
      r.reading.fold(0.0)(_.costUsd),
      r.attempts,
      r.readAt.map(SecondReadStage.timestamp),
      runId
    )
  }

  private def finding(r: SecondReading.Section, settings: ReaderSettings): Seq[AiFinding] =
    r.reading.toSeq
      .flatMap(_.accepted)
      .map(a =>
        AiFinding(
          a.setId,
          a.version,
          a.loinc,
          a.term,
          a.negated,
          a.passage,
          a.startOffset,
          a.endOffset,
          settings.model.id,
          settings.effort,
          Prompt.Version,
          SecondReadStage.timestamp(r.readAt.getOrElse(Instant.EPOCH))
        )
      )

  private def report(labels: Int, results: Seq[SecondReading.Section], off: Option[String]): Unit = {
    def count(status: String) = results.count(_.status == status)
    val asked = results.count(_.asked)
    log.info(
      s"$name: $labels reference labels, ${results.size} sections: ${count(AiSectionRead.Read)} read " +
        s"($asked answers new in this run), ${count(AiSectionRead.Failed)} failed, " +
        s"${count(AiSectionRead.Unread)} unread"
    )
    off.foreach(why => log.warn(s"$name: $why; only saved answers were used"))
    results
      .filter(_.status != AiSectionRead.Read)
      .groupBy(r => (r.status, r.reason.getOrElse("")))
      .toSeq
      .sortBy(_._1)
      .foreach { case ((status, reason), group) =>
        val example = group.head.section
        log.warn(
          s"$name: ${group.size} sections $status: $reason (for example ${example.setId} ${example.loinc})"
        )
      }
  }

  /** The model's own precision and recall on each checked set whose answers are all saved; no request is
    * sent. A score that has not changed keeps its date.
    */
  private def score(settings: ReaderSettings, reader: SecondReader, runId: String)(implicit
      spark: SparkSession
  ): Unit = {
    import spark.implicits._
    val scored = Delta.readOrEmpty[AiScore](AiTables.scores).collect().toSeq
    def scoreOne(set: String): Unit = {
      val (checked, rejects, checksum) = CheckedSet.read(s"${Settings.referenceDir}/$set")
      val labels = checked.collect().toSeq
      def skip(why: String) = log.info(s"$name: $set is not scored: $why")
      if (labels.isEmpty) skip("no checked label")
      else if (rejects.nonEmpty) skip(s"${rejects.size} of its files cannot be used")
      else {
        val sections = SecondReaderEval.sections(labels)
        val missing = sections.count(s => !reader.isCached(s))
        if (sections.isEmpty) skip("none of its sections is here")
        else if (missing > 0) skip(s"$missing of ${sections.size} sections have no saved answer")
        else {
          val readings = sections.map(reader.read)
          val counts = Scorer.score(
            ExtractionScoreStage.checkedItems(labels),
            SecondReaderEval.items(readings.flatMap(_.accepted))
          )
          val row = AiScore(
            settings.model.id,
            Prompt.Version,
            settings.effort,
            set,
            checksum,
            labels.size,
            counts.precision,
            counts.recall,
            readings.map(_.unsupported.size).sum,
            SecondReadStage.timestamp(Instant.now()),
            runId
          )
          if (!SecondReadStage.isNewest(scored, row)) {
            Delta.merge(Seq(row).toDS(), AiTables.scores, Seq("model", "promptVersion", "checkedSet"))
            log.info(
              f"$name: ${row.model} prompt ${row.promptVersion} on $set: " +
                f"precision ${100 * row.precision}%.2f recall ${100 * row.recall}%.2f"
            )
          }
        }
      }
    }
    SecondReadStage.CheckedSets.foreach { set =>
      try scoreOne(set)
      catch {
        case NonFatal(e) => log.warn(s"$name: $set is not scored: ${SecondReading.describe(e)}")
      }
    }
  }
}

object SecondReadStage {

  val Name: String = "labeltext.second_read"

  val CheckedSets: Seq[String] = Seq("checked_labels", "fresh_labels")

  /** The credential the SDK reads from the environment. Only whether one is there. */
  def keyIsSet: Boolean =
    Seq("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN").exists(k => sys.env.get(k).exists(_.trim.nonEmpty))

  private def timestamp(i: Instant): Timestamp =
    Timestamp.from(i.truncatedTo(java.time.temporal.ChronoUnit.MILLIS))

  /** Whether `row` says nothing new: the newest score of its set is of the same model, prompt, effort and
    * files, with the same numbers. An older one is written again, so that the newest score is always that of
    * the model in use.
    */
  def isNewest(scored: Seq[AiScore], row: AiScore): Boolean =
    scored
      .filter(_.checkedSet == row.checkedSet)
      .sortBy(_.scoredAt.getTime)
      .lastOption
      .exists(s => s.copy(scoredAt = row.scoredAt, runId = row.runId) == row)
}
