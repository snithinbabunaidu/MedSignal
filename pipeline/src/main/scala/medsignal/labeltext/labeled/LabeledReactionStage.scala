package medsignal.labeltext.labeled

import java.sql.Timestamp

import medsignal.clean.casedetail.CaseReaction
import medsignal.clean.labels.LabelVersion
import medsignal.common.{
  Cadence,
  Delta,
  ManifestEntry,
  Rejects,
  RunContext,
  RunManifest,
  Stage,
  StageResult,
  Tables
}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.labeltext.matcher.Trie
import medsignal.labeltext.sentences.Sentences
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.{Dataset, SparkSession}
import org.slf4j.LoggerFactory

/** Runs the extractor over the label versions not yet extracted at the current extractor version and merges
  * the rows into `results.LabeledReaction`. Every label version is extracted, not only reference labels.
  */
final class LabeledReactionStage extends Stage {

  val name: String = "labeltext.extract"

  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Full)

  private val log = LoggerFactory.getLogger(getClass)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val v = ExtractorVersion.current()
    val done = RunManifest.loaded(LabeledReactionStage.Source)
    val versions = Delta.read[LabelVersion](Tables.clean("label_version"))
    val pending = versions
      .select("setId", "version")
      .distinct()
      .as[(String, Int)]
      .collect()
      .filterNot { case (s, n) => done.contains(LabeledReactionStage.unit(s, n, v)) }
      .toSeq
    if (pending.isEmpty) {
      log.info(s"$name: nothing to extract at $v")
      StageResult(0L, 0L, 0L)
    } else {
      val keys = pending.toDF("setId", "version")
      val sections = Delta
        .read[LabelSection](Tables.raw("label_section"))
        .join(keys, Seq("setId", "version"), "left_semi")
        .as[LabelSection]
        .persist()
      try {
        val pendingVersions = versions.join(keys, Seq("setId", "version"), "left_semi").as[LabelVersion]
        val (selected, sectionRejects) = Sentences.select(sections, pendingVersions, ctx.runId)
        val (dictionary, synonymRejects) =
          DictionaryLoader.load(Delta.read[CaseReaction](Tables.clean("case_reaction")), ctx.runId)
        val trie = spark.sparkContext.broadcast(Trie.build(dictionary.entries))
        val rows = LabelExtractor.choose(LabelExtractor.mentions(selected, trie), v).persist()
        val written = rows.count()
        Delta.merge(rows, LabeledReactionStage.path, Seq("setId", "version", "term", "extractorVersion"))
        rows.unpersist()
        trie.unpersist()

        val rejects = sectionRejects.union(synonymRejects.toDS()).persist()
        val rejected = rejects.count()
        if (rejected > 0L) Rejects.write(rejects)
        rejects.unpersist()

        LabeledReactionStage.recordAll(pending.map { case (s, n) => LabeledReactionStage.unit(s, n, v) }, v)
        log.info(s"$name: ${pending.size} label versions extracted at $v, $written rows")
        StageResult(sections.count(), written, rejected)
      } finally {
        sections.unpersist()
        ()
      }
    }
  }
}

object LabeledReactionStage {

  val Source: String = "label_extraction"

  def path: String = Tables.results("LabeledReaction")

  def unit(setId: String, version: Int, extractorVersion: String): String =
    s"$setId:$version:$extractorVersion"

  /** The (`setId`, `version`) pairs extracted at `extractorVersion`, from `run_manifest`. */
  def extracted(extractorVersion: String): Set[(String, Int)] = {
    val suffix = s":$extractorVersion"
    RunManifest
      .loaded(Source)
      .filter(_.endsWith(suffix))
      .flatMap { u =>
        val head = u.dropRight(suffix.length)
        val i = head.lastIndexOf(':')
        if (i < 0) None else head.drop(i + 1).toIntOption.map(n => (head.take(i), n))
      }
  }

  /** The same rows `RunManifest.record` writes, one per unit, appended in one commit: a commit per unit takes
    * minutes for thousands of label versions.
    */
  def recordAll(units: Seq[String], extractorVersion: String)(implicit spark: SparkSession): Unit = {
    import spark.implicits._
    val now = new Timestamp(System.currentTimeMillis())
    val rows: Dataset[ManifestEntry] =
      units.map(u => ManifestEntry(Source, u, extractorVersion, None, now)).toDS()
    Delta.append(rows, Tables.ops("run_manifest"))
  }
}
