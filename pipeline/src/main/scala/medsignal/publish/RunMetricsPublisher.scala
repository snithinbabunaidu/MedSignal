package medsignal.publish

import medsignal.common.{RunContext, RunMetric, Tables}
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}

/** `run_metrics`: every row of `ops.run_metrics`. The row of the publish stage itself is recorded after the
  * stage returns, so it is published by the next run.
  */
final class RunMetricsPublisher extends Publisher {

  val table: String = "run_metrics"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS run_metrics (
      |  run_id VARCHAR, stage VARCHAR NOT NULL, rows_in BIGINT, rows_out BIGINT, rows_rejected BIGINT,
      |  duration_ms BIGINT, newest_source_date VARCHAR, recorded_at TIMESTAMP)""".stripMargin
  )

  val columns: Seq[String] = RunMetricsPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("recorded_at", "stage")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    RunMetricsPublisher.scoped(Publisher.optional[RunMetric](Tables.ops("run_metrics")))
  }
}

object RunMetricsPublisher {

  /** `cadence` is not published: the serving table has no such column. */
  val Names: Seq[(String, String)] = Seq(
    "runId" -> "run_id",
    "stage" -> "stage",
    "rowsIn" -> "rows_in",
    "rowsOut" -> "rows_out",
    "rowsRejected" -> "rows_rejected",
    "durationMs" -> "duration_ms",
    "newestSourceDate" -> "newest_source_date",
    "recordedAt" -> "recorded_at"
  )

  def scoped(metrics: Dataset[RunMetric]): DataFrame = Publisher.renamed(metrics, Names)
}
