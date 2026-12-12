package medsignal.labeltext.eval

import java.sql.Timestamp

import medsignal.clean.casedetail.CaseReaction
import medsignal.clean.labels.LabelVersion
import medsignal.common.{Cadence, Delta, Rejects, RunContext, Settings, Stage, StageResult, Tables}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.labeltext.labeled.{ExtractorVersion, LabelExtractor, LabeledReaction}
import medsignal.labeltext.matcher.Trie
import medsignal.labeltext.sentences.Sentences
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.col
import org.slf4j.LoggerFactory

/** The score of one extractor version on one checked set. Row of `ops.extraction_score`, unique on
  * (`extractorVersion`, `checkedSetChecksum`).
  */
final case class ExtractionScore(
    extractorVersion: String,
    checkedSetChecksum: String,
    labels: Int,
    truePositives: Long,
    falsePositives: Long,
    falseNegatives: Long,
    precision: Double,
    recall: Double,
    negatedChecked: Long,
    negatedCorrect: Long,
    negationAccuracy: Double,
    regressed: Boolean,
    scoredAt: Timestamp,
    runId: String
)

/** Scores the current extractor against the checked set and rebuilds the drift report. */
final class ExtractionScoreStage extends Stage {

  val name: String = "labeltext.eval"

  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Full)

  private val log = LoggerFactory.getLogger(getClass)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val v = ExtractorVersion.current()
    val (checked, fileRejects, checksum) = CheckedSet.read(ExtractionScoreStage.checkedDir)
    val rejects = fileRejects.map(_.copy(runId = ctx.runId))
    if (rejects.nonEmpty) Rejects.write(rejects.toDS())
    val labels = checked.collect().toSeq
    val scores = Delta.readOrEmpty[ExtractionScore](ExtractionScoreStage.scorePath).collect().toSeq
    val already = scores.exists(s => s.extractorVersion == v && s.checkedSetChecksum == checksum)

    val (itemsIn, written, regressed) =
      if (labels.isEmpty) {
        log.warn(s"$name: no checked labels under ${ExtractionScoreStage.checkedDir}; nothing scored")
        (0L, 0L, Option.empty[(ExtractionScore, ExtractionScore)])
      } else if (already) {
        log.info(s"$name: $v is already scored on checked set $checksum")
        (ExtractionScoreStage.checkedItems(labels).size.toLong, 0L, None)
      } else {
        val results = ExtractionScoreStage.checkedItems(labels)
        val extracted = ExtractionScoreStage.extractedItems(labels, ctx.runId)
        val counts = Scorer.score(results, extracted)
        val previous = ExtractionScoreStage.previous(scores, v, Some(checksum))
        val isWorse = previous.exists(p => counts.precision < p.precision || counts.recall < p.recall)
        val row = ExtractionScoreStage.row(v, checksum, labels.size, counts, isWorse, ctx.runId)
        Delta.merge(
          Seq(row).toDS(),
          ExtractionScoreStage.scorePath,
          Seq("extractorVersion", "checkedSetChecksum")
        )
        log.info(
          s"$name: $v on $checksum: precision ${row.precision}, recall ${row.recall}, " +
            s"negation accuracy ${row.negationAccuracy}, over-negated ${counts.overNegated}"
        )
        val (falsePositives, falseNegatives) = Scorer.misses(results, extracted)
        def top(items: Set[Item]) =
          Scorer.topTerms(items, 20).map { case (t, n) => s"$t ($n)" }.mkString(", ")
        log.info(s"$name: top false positives: ${top(falsePositives)}")
        log.info(s"$name: top false negatives: ${top(falseNegatives)}")
        (results.size.toLong, 1L, previous.filter(_ => isWorse).map(p => (p, row)))
      }

    val drift =
      ExtractionScoreStage.rebuildDrift(v, ExtractionScoreStage.previous(scores, v, None), ctx.runId)
    regressed.foreach { case (before, now) =>
      if (ExtractionScoreStage.failOnRegression)
        throw new IllegalStateException(
          s"$name: extraction regressed: ${before.extractorVersion} precision ${before.precision} recall " +
            s"${before.recall}; $v precision ${now.precision} recall ${now.recall}"
        )
    }
    StageResult(itemsIn, written + drift, rejects.size.toLong)
  }
}

object ExtractionScoreStage {

  def scorePath: String = Tables.ops("extraction_score")

  def driftPath: String = Tables.ops("extraction_drift")

  def checkedDir: String = s"${Settings.referenceDir}/checked_labels"

  def failOnRegression: Boolean = {
    val key = "medsignal.extraction.failOnRegression"
    val config = Settings.config
    config.hasPath(key) && config.getBoolean(key)
  }

  /** The newest score of another extractor version, on the same checked set when `checksum` is given. */
  def previous(
      scores: Seq[ExtractionScore],
      current: String,
      checksum: Option[String]
  ): Option[ExtractionScore] =
    scores
      .filter(s => s.extractorVersion != current && checksum.forall(_ == s.checkedSetChecksum))
      .sortBy(_.scoredAt.getTime)
      .lastOption

  def checkedItems(labels: Seq[CheckedLabel]): Set[Item] =
    labels.flatMap(l => l.reactions.map(r => Item(l.setId, l.version, r.loinc, r.term, r.negated))).toSet

  /** The extractor run on the annotated sections of the checked labels; a term's flag is negated only when
    * every mention of it in the section is.
    */
  def extractedItems(labels: Seq[CheckedLabel], runId: String)(implicit spark: SparkSession): Set[Item] = {
    import spark.implicits._
    val annotated = labels
      .flatMap(l => l.sectionsAnnotated.map(c => (l.setId, l.version, c)))
      .toDF("setId", "version", "loinc")
    val sections = Delta
      .read[LabelSection](Tables.raw("label_section"))
      .join(annotated, Seq("setId", "version", "loinc"), "left_semi")
      .as[LabelSection]
    val versions = Delta.read[LabelVersion](Tables.clean("label_version"))
    val (selected, _) = Sentences.select(sections, versions, runId)
    val (dictionary, _) =
      DictionaryLoader.load(Delta.read[CaseReaction](Tables.clean("case_reaction")), runId)
    val trie = spark.sparkContext.broadcast(Trie.build(dictionary.entries))
    LabelExtractor
      .mentions(selected, trie)
      .map(m => Item(m.setId, m.version, m.loinc, m.term, m.negated))
      .collect()
      .groupBy(_.key)
      .values
      .map(group => group.head.copy(negated = group.forall(_.negated)))
      .toSet
  }

  def row(
      v: String,
      checksum: String,
      labels: Int,
      c: Counts,
      regressed: Boolean,
      runId: String
  ): ExtractionScore =
    ExtractionScore(
      v,
      checksum,
      labels,
      c.truePositives,
      c.falsePositives,
      c.falseNegatives,
      c.precision,
      c.recall,
      c.negatedChecked,
      c.negatedCorrect,
      c.negationAccuracy,
      regressed,
      new Timestamp(System.currentTimeMillis()),
      runId
    )

  /** Overwrites `ops.extraction_drift`; returns its row count. */
  def rebuildDrift(current: String, previous: Option[ExtractionScore], runId: String)(implicit
      spark: SparkSession
  ): Long = {
    import spark.implicits._
    val rows: Dataset[LabeledReaction] = Delta.readOrEmpty[LabeledReaction](Tables.results("LabeledReaction"))
    val byLabel = Drift.labelVersions(rows, current, runId)
    val drift = previous
      .map(p => byLabel.union(Drift.extractorVersions(rows, p.extractorVersion, current, runId)))
      .getOrElse(byLabel)
      .persist()
    try {
      Delta.overwrite(drift, driftPath)
      Delta.read[ExtractionDrift](driftPath).filter(col("runId") === runId).count()
    } finally {
      drift.unpersist()
      ()
    }
  }
}
