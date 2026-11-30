package medsignal.common

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RunMetricsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  behavior of "RunMetrics"

  it should "return one row with the same counts, run id and cadence after record" in {
    val ctx = testContext(Cadence.Quarterly)
    RunMetrics.record("raw.faers", 100L, 97L, 3L, 1234L, Some("20240930"))

    val metrics = Delta.read[RunMetric](Tables.ops("run_metrics")).collect()
    metrics should have length 1
    val metric = metrics.head
    (metric.runId, metric.stage, metric.cadence) shouldBe ((ctx.runId, "raw.faers", "quarterly"))
    (metric.rowsIn, metric.rowsOut, metric.rowsRejected, metric.durationMs) shouldBe ((100L, 97L, 3L, 1234L))
    metric.newestSourceDate shouldBe Some("20240930")
  }

  behavior of "RunContext.start"

  it should "make a new run id each time, in the documented shape" in {
    val first = testContext()
    val second = testContext()
    first.runId should not be second.runId
    first.runId should fullyMatch regex """\d{8}-\d{6}-[0-9a-f]{6}"""
    RunContext.currentRunId(spark) shouldBe second.runId
  }
}
