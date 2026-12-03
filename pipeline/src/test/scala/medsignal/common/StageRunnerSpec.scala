package medsignal.common

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** Test stage: writes one marker row and reports fixed counts. It never calls `RunMetrics.record`. */
class EchoStage extends Stage {
  val name: String = "test.echo"
  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    import ctx.spark.implicits._
    Delta.overwrite(Seq(ctx.runId).toDS(), Tables.ops("echo_marker"))
    StageResult(rowsIn = 3L, rowsOut = 2L, rowsRejected = 1L, newestSourceDate = Some("20240930"))
  }
}

/** Test stage that always fails. */
class BoomStage extends Stage {
  val name: String = "test.boom"
  val cadences: Set[Cadence] = Set(Cadence.Full)
  def run(ctx: RunContext): StageResult = throw new IllegalStateException("boom")
}

class StageRunnerSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def metrics: Array[RunMetric] = Delta.readOrEmpty[RunMetric](Tables.ops("run_metrics")).collect()

  behavior of "StageRunner"

  it should "run a stage named in a conf file" in {
    val stage = StageRunner.load("test.echo", "F7/stages")
    stage.map(_.name) shouldBe Right("test.echo")
    val ctx = testContext()
    stage.map(StageRunner.run(_, ctx)) shouldBe Right(StageResult(3L, 2L, 1L, Some("20240930")))
    Delta.read[String](Tables.ops("echo_marker")).collect() shouldBe Array(ctx.runId)
  }

  it should "fail for an unknown stage name" in {
    StageRunner.load("no.such.stage", "F7/stages").left.map(_.contains("no.such.stage")) shouldBe Left(true)
  }

  it should "fail for a class that is not a Stage" in {
    StageRunner.load("test.notastage", "F7/stages").left.map(_.contains("is not a Stage")) shouldBe Left(true)
  }

  it should "record one run_metrics row with the stage name, the counts and a duration" in {
    val before = metrics.length
    val ctx = testContext(Cadence.Weekly)
    StageRunner.run(new EchoStage, ctx)

    val added = metrics.filter(_.runId == ctx.runId)
    metrics.length shouldBe before + 1
    added.map(m => (m.stage, m.cadence, m.rowsIn, m.rowsOut, m.rowsRejected, m.newestSourceDate)) shouldBe
      Array(("test.echo", "weekly", 3L, 2L, 1L, Some("20240930")))
    added.head.durationMs should be >= 0L
  }

  it should "record nothing when the stage throws" in {
    val before = metrics.length
    an[IllegalStateException] should be thrownBy StageRunner.run(new BoomStage, testContext())
    metrics.length shouldBe before
  }

  behavior of "StageRunner.parseArguments"

  it should "default to the full cadence" in {
    StageRunner.parseArguments(Seq("raw.faers")) shouldBe Right(
      StageRunner.Arguments("raw.faers", Cadence.Full, None)
    )
  }

  it should "read the cadence and the as-of quarter" in {
    StageRunner.parseArguments(Seq("backtest.asof", "--cadence", "quarterly", "--as-of", "2024Q3")) shouldBe
      Right(StageRunner.Arguments("backtest.asof", Cadence.Quarterly, Some("2024Q3")))
  }

  it should "reject a missing stage name, an unknown option and an unknown cadence" in {
    StageRunner.parseArguments(Seq.empty).isLeft shouldBe true
    StageRunner.parseArguments(Seq("raw.faers", "--verbose")).isLeft shouldBe true
    StageRunner.parseArguments(Seq("raw.faers", "--cadence", "monthly")).isLeft shouldBe true
  }

  behavior of "Cadence.parse"

  it should "accept daily, WEEKLY, Quarterly and full, and reject anything else" in {
    Cadence.parse("daily") shouldBe Right(Cadence.Daily)
    Cadence.parse("WEEKLY") shouldBe Right(Cadence.Weekly)
    Cadence.parse("Quarterly") shouldBe Right(Cadence.Quarterly)
    Cadence.parse("full") shouldBe Right(Cadence.Full)
    Cadence.parse("monthly").isLeft shouldBe true
  }
}
