package medsignal.publish

import medsignal.common.RunContext
import medsignal.labeltext.second.{AiScore, AiTables}
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}

/** `ai_score`: the model's own precision and recall on each checked set. */
final class AiScorePublisher extends Publisher {

  val table: String = "ai_score"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS ai_score (
      |  model VARCHAR NOT NULL, prompt_version INT NOT NULL, checked_set VARCHAR NOT NULL, labels INT NOT NULL,
      |  precision_score DOUBLE PRECISION, recall_score DOUBLE PRECISION, quotes_missing INT,
      |  scored_at TIMESTAMP, PRIMARY KEY (model, prompt_version, checked_set))""".stripMargin
  )

  val columns: Seq[String] = AiScorePublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("scored_at", "checked_set")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    AiScorePublisher.scoped(Publisher.optional[AiScore](AiTables.scores))
  }
}

object AiScorePublisher {

  val Names: Seq[(String, String)] = Seq(
    "model" -> "model",
    "promptVersion" -> "prompt_version",
    "checkedSet" -> "checked_set",
    "labels" -> "labels",
    "precision" -> "precision_score",
    "recall" -> "recall_score",
    "quotesMissing" -> "quotes_missing",
    "scoredAt" -> "scored_at"
  )

  def scoped(scores: Dataset[AiScore]): DataFrame = Publisher.renamed(scores, Names)
}
