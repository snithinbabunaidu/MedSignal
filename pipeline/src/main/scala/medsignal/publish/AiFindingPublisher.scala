package medsignal.publish

import medsignal.common.{Delta, RunContext}
import medsignal.labeltext.labeled.{ExtractorVersion, LabeledReaction, LabeledReactionStage}
import medsignal.labeltext.second.{
  AiComparison,
  AiFinding,
  AiPair,
  AiSectionRead,
  AiTables,
  ReferenceSections
}
import medsignal.signals.group.TermGroups
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{broadcast, col}

/** `ai_finding`: what the second reader and the rules say about the label, for the drug and term pairs in
  * `signal`. It changes no signal: a pharmacist confirms what the model found.
  */
final class AiFindingPublisher extends Publisher {

  val table: String = "ai_finding"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS ai_finding (
      |  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, set_id VARCHAR NOT NULL, version INT NOT NULL,
      |  loinc VARCHAR, negated BOOLEAN NOT NULL, passage VARCHAR, start_offset INT, end_offset INT,
      |  comparison VARCHAR NOT NULL, model VARCHAR NOT NULL, prompt_version INT NOT NULL, read_at TIMESTAMP,
      |  PRIMARY KEY (rxcui, term))""".stripMargin
  )

  val columns: Seq[String] = AiFindingPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("rxcui", "term")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val findings = Publisher.optional[AiFinding](AiTables.findings).collect().toSeq
    val reads = Publisher.optional[AiSectionRead](AiTables.reads).collect().toSeq
    val pairs = if (findings.isEmpty && reads.isEmpty) Nil else compare(ctx, findings, reads)
    AiFindingPublisher.scoped(pairs.toDS(), Publisher.optional[Signal](SignalPublisher.path))
  }

  private def compare(ctx: RunContext, findings: Seq[AiFinding], reads: Seq[AiSectionRead])(implicit
      spark: SparkSession
  ): Seq[AiPair] = {
    import spark.implicits._
    val (refs, _) = ReferenceSections.load(ctx.runId)
    // the version is computed from the synonym file, which is there whenever the rules have read a label
    if (!Delta.exists(LabeledReactionStage.path)) Nil
    else {
      val v = ExtractorVersion.current()
      val groups = TermGroups.load()
      val keys = refs.map(r => (r.setId, r.version)).distinct.toDF("setId", "version")
      val rules = groups
        .labeled(
          Delta
            .read[LabeledReaction](LabeledReactionStage.path)
            .filter(col("extractorVersion") === v)
            .join(broadcast(keys), Seq("setId", "version"), "left_semi")
            .as[LabeledReaction]
        )
        .collect()
        .toSeq
      AiComparison.pairs(refs, findings, rules, reads, groups, LabeledReactionStage.extracted(v))
    }
  }
}

object AiFindingPublisher {

  val Names: Seq[(String, String)] = Seq(
    "rxcui" -> "rxcui",
    "term" -> "term",
    "setId" -> "set_id",
    "version" -> "version",
    "loinc" -> "loinc",
    "negated" -> "negated",
    "passage" -> "passage",
    "startOffset" -> "start_offset",
    "endOffset" -> "end_offset",
    "comparison" -> "comparison",
    "model" -> "model",
    "promptVersion" -> "prompt_version",
    "readAt" -> "read_at"
  )

  /** The pairs that are signals. */
  def scoped(pairs: Dataset[AiPair], signals: Dataset[Signal]): DataFrame =
    Publisher.renamed(
      signals.select(col("rxcui"), col("term")).join(broadcast(pairs), Seq("rxcui", "term")),
      Names
    )
}
