package medsignal.publish

import medsignal.common.{RunContext, Tables}
import medsignal.quality.CheckResult
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}

/** `check_result`: every row of `ops.check_result`, which the quality checks write. The health page shows the
  * rows of the newest run. The column `check` is written in quotes because the word is reserved.
  */
final class CheckResultPublisher extends Publisher {

  val table: String = "check_result"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS check_result (
      |  run_id VARCHAR NOT NULL, "check" VARCHAR NOT NULL, target VARCHAR NOT NULL, status VARCHAR NOT NULL,
      |  observed DOUBLE PRECISION, threshold DOUBLE PRECISION, message VARCHAR, checked_at TIMESTAMP)""".stripMargin
  )

  val columns: Seq[String] = CheckResultPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("checked_at", "check", "target")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    CheckResultPublisher.scoped(Publisher.optional[CheckResult](Tables.ops("check_result")))
  }
}

object CheckResultPublisher {

  val Names: Seq[(String, String)] = Seq(
    "runId" -> "run_id",
    "check" -> "check",
    "target" -> "target",
    "status" -> "status",
    "observed" -> "observed",
    "threshold" -> "threshold",
    "message" -> "message",
    "checkedAt" -> "checked_at"
  )

  def scoped(results: Dataset[CheckResult]): DataFrame = Publisher.renamed(results, Names)
}
