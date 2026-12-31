package medsignal.publish

import medsignal.common.RunContext
import medsignal.results.recall.{Recall, RecallCodes, RecallReading, RecallResults, RecallText}
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.col

/** `recall_notice`: every recall with its code text, whatever its drug, because a site's stock is not limited
  * to the fixed formulary. The `recall` table keeps its narrower scope.
  */
final class RecallNoticePublisher extends Publisher {

  val table: String = "recall_notice"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS recall_notice (
      |  recall_number VARCHAR PRIMARY KEY, rxcui VARCHAR, classification VARCHAR NOT NULL,
      |  status VARCHAR NOT NULL, reason VARCHAR, product_text VARCHAR, code_text VARCHAR, firm VARCHAR,
      |  report_date DATE NOT NULL, source_url VARCHAR, ndcs INT NOT NULL, lots INT NOT NULL,
      |  all_lots BOOLEAN NOT NULL, lot_range BOOLEAN NOT NULL)""".stripMargin
  )

  val columns: Seq[String] = RecallNoticePublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("recall_number")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    RecallNoticePublisher.joined(
      Publisher.optional[Recall](RecallResults.path),
      Publisher.optional[RecallReading](RecallCodes.readingPath),
      Publisher.optional[RecallText](RecallCodes.textPath)
    )
  }
}

object RecallNoticePublisher {

  val Names: Seq[(String, String)] = Seq(
    "recallNumber" -> "recall_number",
    "rxcui" -> "rxcui",
    "classification" -> "classification",
    "status" -> "status",
    "reason" -> "reason",
    "productText" -> "product_text",
    "codeText" -> "code_text",
    "firm" -> "firm",
    "reportDate" -> "report_date",
    "sourceUrl" -> "source_url",
    "ndcs" -> "ndcs",
    "lots" -> "lots",
    "allLots" -> "all_lots",
    "lotRange" -> "lot_range"
  )

  /** Only recalls that have been read: one without a reading would look like one that names no lot. */
  def joined(
      recalls: Dataset[Recall],
      readings: Dataset[RecallReading],
      texts: Dataset[RecallText]
  ): DataFrame =
    Publisher.renamed(
      recalls
        .join(readings.drop(col("status")), "recallNumber")
        .join(texts, "recallNumber"),
      Names
    )
}
