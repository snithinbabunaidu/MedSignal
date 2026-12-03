package medsignal.quality

import java.sql.Timestamp
import java.util.concurrent.atomic.AtomicInteger

import medsignal.common.{Cadence, RunContext, RunMetric, Stage, StageResult}
import org.apache.spark.sql.Encoders

/** A table with a one-column key and an optional column. */
final case class Widget(id: Long, name: String, weight: Option[Double])

/** A table with a two-column key and a nested column. */
final case class Part(widgetId: Long, position: Int, tags: Seq[String])

/** Stands for the stage that follows the checks, and remembers how often it was called. */
class AfterChecks extends Stage {
  val name: String = "publish.fake"
  val cadences: Set[Cadence] = Cadence.all.toSet
  def run(ctx: RunContext): StageResult = {
    AfterChecks.calls.incrementAndGet()
    StageResult(1L, 1L, 0L)
  }
}

object AfterChecks {
  val calls: AtomicInteger = new AtomicInteger(0)
}

object Fixtures {

  // the schema and the keys of each test table are stated once, here
  implicit val widgetCheck: TableCheck[Widget] = TableCheck.of[Widget](Seq("id"))(Encoders.product[Widget])
  implicit val partCheck: TableCheck[Part] =
    TableCheck.of[Part](Seq("widgetId", "position"))(Encoders.product[Part])

  val widgets: Seq[Widget] =
    Seq(Widget(1L, "bolt", Some(0.5)), Widget(2L, "nut", None), Widget(3L, "washer", Some(0.1)))

  val parts: Seq[Part] = Seq(Part(1L, 1, Seq("steel")), Part(1L, 2, Nil), Part(2L, 1, Seq("brass", "small")))

  val at: Timestamp = Timestamp.valueOf("2026-12-03 10:00:00")

  def metric(
      runId: String,
      stage: String,
      rowsIn: Long,
      rowsRejected: Long,
      newestSourceDate: Option[String] = None
  ): RunMetric =
    RunMetric(runId, stage, "full", rowsIn, rowsIn - rowsRejected, rowsRejected, 1L, newestSourceDate, at)
}
