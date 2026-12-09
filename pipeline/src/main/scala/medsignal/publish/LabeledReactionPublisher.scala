package medsignal.publish

import medsignal.clean.labels.{LabelVersion, LabelVersionStage}
import medsignal.common.{Delta, RunContext, Tables}
import medsignal.labeltext.labeled.{ExtractorVersion, LabeledReaction, LabeledReactionStage}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{broadcast, col}

/** `labeled_reaction`: the reactions the current extractor found on the reference labels of formulary drugs,
  * with the drug of the label, because the application looks reactions up by drug.
  */
final class LabeledReactionPublisher extends Publisher {

  val table: String = "labeled_reaction"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS labeled_reaction (
      |  rxcui VARCHAR NOT NULL, set_id VARCHAR NOT NULL, version INT NOT NULL, term VARCHAR NOT NULL,
      |  extractor_version VARCHAR NOT NULL, loinc VARCHAR NOT NULL, passage VARCHAR NOT NULL,
      |  start_offset INT NOT NULL, end_offset INT NOT NULL, negated BOOLEAN NOT NULL,
      |  PRIMARY KEY (set_id, version, term, extractor_version))""".stripMargin,
    "CREATE INDEX IF NOT EXISTS labeled_reaction_rxcui ON labeled_reaction(rxcui)"
  )

  val columns: Seq[String] = LabeledReactionPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("rxcui", "set_id", "version", "term")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    // the version is computed from the synonym file, which a machine without label tables may not have
    val version =
      if (Delta.exists(LabeledReactionStage.path)) ExtractorVersion.current()
      else LabeledReactionPublisher.NoVersion
    LabeledReactionPublisher.scoped(
      Publisher.optional[LabeledReaction](LabeledReactionStage.path),
      Publisher.optional[LabelVersion](LabelVersionStage.path),
      Delta.read[FormularyDrug](Tables.raw("formulary")),
      version
    )
  }
}

object LabeledReactionPublisher {

  /** Stands for the extractor version when there is no reaction to publish. */
  val NoVersion: String = ""

  val Names: Seq[(String, String)] = Seq(
    "rxcui" -> "rxcui",
    "setId" -> "set_id",
    "version" -> "version",
    "term" -> "term",
    "extractorVersion" -> "extractor_version",
    "loinc" -> "loinc",
    "passage" -> "passage",
    "startOffset" -> "start_offset",
    "endOffset" -> "end_offset",
    "negated" -> "negated"
  )

  /** Rows of `extractorVersion` on a reference label version whose drug is on the formulary. */
  def scoped(
      reactions: Dataset[LabeledReaction],
      versions: Dataset[LabelVersion],
      formulary: Dataset[FormularyDrug],
      extractorVersion: String
  ): DataFrame = {
    val reference = versions.filter(_.isReference).select(col("setId"), col("version"), col("rxcui"))
    Publisher.renamed(
      reactions
        .filter(col("extractorVersion") === extractorVersion)
        .join(reference, Seq("setId", "version"))
        .join(broadcast(formulary.select(col("rxcui"))), Seq("rxcui"), "left_semi"),
      Names
    )
  }
}
