package medsignal.quality

import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import com.typesafe.config.ConfigFactory
import medsignal.clean.cases.Case
import medsignal.common.{Delta, RunMetric, SparkTestSession, StageResult, Tables}
import medsignal.quality.Fixtures.{widgetCheck, widgets}
import medsignal.run.{Main, Orchestrator, Ran, Registered}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** The checks as part of a run: through the orchestrator, and through the command line entry point. */
class QualityRunSpec extends AnyFlatSpec with should.Matchers with SparkTestSession with BeforeAndAfterEach {

  import spark.implicits._

  override protected def beforeEach(): Unit = {
    super.beforeEach()
    System.setProperty("medsignal.dataDir", Files.createTempDirectory(dataDir, "test").toString)
    ConfigFactory.invalidateCaches()
    AfterChecks.calls.set(0)
  }

  private val settings = QualitySettings(
    rowCount = RowCountLimits(maxDropShare = 0.05, maxGrowthShare = 0.50),
    rejects = RejectLimits(maxShare = 0.01, perStage = Map.empty),
    maxAgeDays = Map.empty,
    extraction = ExtractionLimits(tolerance = 0.0, minPrecision = 0.0, minRecall = 0.0),
    tables = Seq(TableSpec.of[Widget]("clean.widget"))
  )

  /** quality.checks, then the stage that stands for publishing. */
  private def plan: Seq[Registered] = Seq(
    Registered(
      new QualityStage(() => Right(settings), () => Instant.parse("2026-12-03T12:00:00Z")),
      after = Nil,
      always = true
    ),
    Registered(new AfterChecks, after = Seq("quality.checks"), always = false)
  )

  private def stagesWithMetrics(runId: String): Seq[String] =
    Delta
      .readOrEmpty[RunMetric](Tables.ops("run_metrics"))
      .filter(_.runId == runId)
      .map(_.stage)
      .collect()
      .toSeq
      .sorted

  private def checkRows(runId: String): Seq[CheckResult] =
    Delta.readOrEmpty[CheckResult](Tables.ops("check_result")).filter(_.runId == runId).collect().toSeq

  behavior of "quality.checks in a run"

  it should "stop the run at a failed check, so the stage after it is never run" in {
    Delta.overwrite((widgets ++ widgets.take(2)).toDS(), Tables.clean("widget"))
    val ctx = testContext()

    val report = Orchestrator.run(plan, ctx)

    report.failure shouldBe Some(("quality.checks", "keys clean.widget: 2 duplicated keys (allowed 0)"))
    report.outcomes.map(_._1) shouldBe Seq("quality.checks")
    AfterChecks.calls.get() shouldBe 0
    Main.summary(report).last shouldBe "Run stopped at quality.checks. Later stages were not run."

    // the results are on record although the stage failed; a failed stage has no metrics row
    checkRows(ctx.runId).filter(_.failed).map(_.line) shouldBe
      Seq("keys clean.widget: 2 duplicated keys (allowed 0)")
    stagesWithMetrics(ctx.runId) shouldBe empty
  }

  it should "let the run continue when every check passes, and be recorded once by the runner" in {
    Delta.overwrite(widgets.toDS(), Tables.clean("widget"))
    val ctx = testContext()

    val report = Orchestrator.run(plan, ctx)

    report.failure shouldBe None
    report.outcomes.collect { case (name, Ran(result, _)) => name -> result } shouldBe Seq(
      // schema, row count and keys ran; rejects, extraction and the AI reader had nothing to read
      "quality.checks" -> StageResult(rowsIn = 3L, rowsOut = 7L, rowsRejected = 0L),
      "publish.fake" -> StageResult(1L, 1L, 0L)
    )
    AfterChecks.calls.get() shouldBe 1
    stagesWithMetrics(ctx.runId) shouldBe Seq("publish.fake", "quality.checks")
  }

  behavior of "medsignal.run.Main with quality.checks registered"

  private val printed = new AtomicReference(Vector.empty[String])

  /** The two stage files under C5/stages, the test session, and the console captured. */
  private def environment: Main.Environment =
    Main.Environment(
      stagesFolder = "C5/stages",
      hooksFolder = "C5/no-hooks",
      print = line => { printed.updateAndGet(lines => lines :+ line); () },
      session = _ => spark,
      stopSessionWhenDone = false
    )

  /** A row of `clean.case` with the columns of the real table; only the ids matter here. */
  private def aCase(caseid: Long, primaryid: Long): Case =
    Case(caseid, primaryid, 1, "2024Q1", None, dateIsPartial = false, None, None, None, None)

  it should "exit with code 2 and print one line per failed check" in {
    printed.set(Vector.empty)
    // the shipped configuration lists clean.case with its class and the key caseid; caseid 7 is here twice
    Delta.overwrite(Seq(aCase(7L, 71L), aCase(7L, 72L), aCase(8L, 81L)).toDS(), Tables.clean("case"))

    Main.execute(Seq("run", "daily"), environment) shouldBe 2

    val output = printed.get()
    output.exists(
      _.matches("""quality\.checks\s+failed\s+keys clean\.case: 1 duplicated key \(allowed 0\)""")
    ) shouldBe true
    output.last shouldBe "Run stopped at quality.checks. Later stages were not run."
    AfterChecks.calls.get() shouldBe 0
  }

  it should "exit with code 0 and run the next stage when nothing fails" in {
    printed.set(Vector.empty)
    Delta.overwrite(Seq(aCase(7L, 71L), aCase(8L, 81L)).toDS(), Tables.clean("case"))

    Main.execute(Seq("run", "daily"), environment) shouldBe 0

    AfterChecks.calls.get() shouldBe 1
    // three checks ran on clean.case (schema, row count, keys); the other results are skipped
    printed.get().exists(_.matches("""quality\.checks\s+ran\s+in=3 out=56 rejected=0 .*""")) shouldBe true
  }
}
