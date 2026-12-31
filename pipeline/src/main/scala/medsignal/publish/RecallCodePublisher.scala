package medsignal.publish

import medsignal.clean.recalls.RecallIdentifiers
import medsignal.common.RunContext
import medsignal.results.recall.{RecallCode, RecallCodes}
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, when}

/** `recall_code`: the NDCs and lot numbers read from recalls. `product` is the first nine digits of an NDC,
  * empty for a lot and for a 10-digit code, whose product cannot be told.
  */
final class RecallCodePublisher extends Publisher {

  val table: String = "recall_code"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS recall_code (
      |  recall_number VARCHAR NOT NULL, kind VARCHAR NOT NULL, code VARCHAR NOT NULL, product VARCHAR,
      |  field VARCHAR NOT NULL, found VARCHAR NOT NULL, found_at INT NOT NULL,
      |  PRIMARY KEY (recall_number, kind, code))""".stripMargin,
    "CREATE INDEX IF NOT EXISTS recall_code_product ON recall_code(product)",
    "CREATE INDEX IF NOT EXISTS recall_code_code ON recall_code(code)"
  )

  val columns: Seq[String] =
    Seq("recall_number", "kind", "code", "product", "field", "found", "found_at")

  override val sortedBy: Seq[String] = Seq("product", "recall_number")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    RecallCodePublisher.rows(Publisher.optional[RecallCode](RecallCodes.path))
  }
}

object RecallCodePublisher {

  def rows(codes: Dataset[RecallCode]): DataFrame =
    codes
      .select(
        col("recallNumber").as("recall_number"),
        col("kind"),
        col("value").as("code"),
        when(
          col("kind").isin(RecallIdentifiers.Ndc11, RecallIdentifiers.Ndc9),
          col("value").substr(1, 9)
        ).as("product"),
        col("field"),
        col("found"),
        col("start").as("found_at")
      )
}
