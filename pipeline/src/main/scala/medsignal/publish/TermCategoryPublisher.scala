package medsignal.publish

import medsignal.common.RunContext
import medsignal.signals.category.{TermCategory, TermCategoryStage}
import org.apache.spark.sql.{DataFrame, SparkSession}

/** `term_category`: the reaction terms that are not clinical reactions. The application keeps them out of the
  * ranked list and can still show them.
  */
final class TermCategoryPublisher extends Publisher {

  val table: String = "term_category"

  val ddl: Seq[String] = Seq(
    "CREATE TABLE IF NOT EXISTS term_category (term VARCHAR PRIMARY KEY, category VARCHAR NOT NULL)"
  )

  val columns: Seq[String] = Seq("term", "category")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    Publisher.optional[TermCategory](TermCategoryStage.Path).select("term", "category")
  }
}
