package medsignal.publish

import medsignal.common.RunContext
import medsignal.labeltext.eval.{ExtractionScore, ExtractionScoreStage}
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}

/** `extraction_score`: the three scores of every scored extractor version. `precision` and `recall` are
  * published as `precision_score` and `recall_score`, because both words mean something in SQL.
  */
final class ExtractionScorePublisher extends Publisher {

  val table: String = "extraction_score"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS extraction_score (
      |  extractor_version VARCHAR NOT NULL, precision_score DOUBLE PRECISION,
      |  recall_score DOUBLE PRECISION, negation_accuracy DOUBLE PRECISION, scored_at TIMESTAMP)""".stripMargin
  )

  val columns: Seq[String] = ExtractionScorePublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("scored_at", "extractor_version")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    ExtractionScorePublisher.scoped(Publisher.optional[ExtractionScore](ExtractionScoreStage.scorePath))
  }
}

object ExtractionScorePublisher {

  val Names: Seq[(String, String)] = Seq(
    "extractorVersion" -> "extractor_version",
    "precision" -> "precision_score",
    "recall" -> "recall_score",
    "negationAccuracy" -> "negation_accuracy",
    "scoredAt" -> "scored_at"
  )

  def scoped(scores: Dataset[ExtractionScore]): DataFrame = Publisher.renamed(scores, Names)
}
