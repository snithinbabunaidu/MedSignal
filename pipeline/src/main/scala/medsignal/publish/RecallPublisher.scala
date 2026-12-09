package medsignal.publish

import medsignal.common.RunContext
import medsignal.results.recall.{Recall, RecallResults}
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}

/** `recall`: the recalls of formulary drugs, and the recalls whose drug could not be resolved, which stay
  * visible so that nobody takes an unresolved recall for no recall.
  */
final class RecallPublisher extends Publisher {

  val table: String = "recall"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS recall (
      |  recall_number VARCHAR PRIMARY KEY, rxcui VARCHAR, classification VARCHAR NOT NULL,
      |  status VARCHAR NOT NULL, reason VARCHAR, product_text VARCHAR, firm VARCHAR,
      |  initiation_date DATE, report_date DATE NOT NULL, termination_date DATE,
      |  source_url VARCHAR, on_formulary BOOLEAN NOT NULL)""".stripMargin,
    "CREATE INDEX IF NOT EXISTS recall_status ON recall(status)"
  )

  val columns: Seq[String] = RecallPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("recall_number")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    RecallPublisher.scoped(Publisher.optional[Recall](RecallResults.path))
  }
}

object RecallPublisher {

  val Names: Seq[(String, String)] = Seq(
    "recallNumber" -> "recall_number",
    "rxcui" -> "rxcui",
    "classification" -> "classification",
    "status" -> "status",
    "reason" -> "reason",
    "productText" -> "product_text",
    "firm" -> "firm",
    "initiationDate" -> "initiation_date",
    "reportDate" -> "report_date",
    "terminationDate" -> "termination_date",
    "sourceUrl" -> "source_url",
    "onFormulary" -> "on_formulary"
  )

  def scoped(recalls: Dataset[Recall]): DataFrame =
    Publisher.renamed(recalls.filter(r => r.onFormulary || r.rxcui.isEmpty), Names)
}
