package medsignal.common

import java.sql.Timestamp

import org.apache.spark.sql.SparkSession

/** What one stage did in one run. Row of `run_metrics`. */
final case class RunMetric(
    runId: String,
    stage: String,
    cadence: String,
    rowsIn: Long,
    rowsOut: Long,
    rowsRejected: Long,
    durationMs: Long,
    newestSourceDate: Option[String],
    recordedAt: Timestamp
)

/**
 * Writer of `run_metrics`. Its only caller in production code is `StageRunner.run`;
 * a stage returns its counts in `StageResult` and never calls this.
 */
object RunMetrics {

  /** The run id and cadence come from the session, where `RunContext.start` put them. */
  def record(
      stage: String,
      rowsIn: Long,
      rowsOut: Long,
      rowsRejected: Long,
      durationMs: Long,
      newestSourceDate: Option[String]
  ): Unit = {
    val spark = SparkSession.active
    import spark.implicits._
    val metric = RunMetric(
      runId = RunContext.currentRunId(spark),
      stage = stage,
      cadence = RunContext.currentCadence(spark),
      rowsIn = rowsIn,
      rowsOut = rowsOut,
      rowsRejected = rowsRejected,
      durationMs = durationMs,
      newestSourceDate = newestSourceDate,
      recordedAt = new Timestamp(System.currentTimeMillis())
    )
    Delta.append(Seq(metric).toDS(), Tables.ops("run_metrics"))
  }
}
