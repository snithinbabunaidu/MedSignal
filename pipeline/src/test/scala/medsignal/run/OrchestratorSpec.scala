package medsignal.run

import medsignal.common.{Cadence, Delta, RunMetric, SparkTestSession, StageResult, Tables}
import medsignal.run.FakeStage.{idle, registered}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class OrchestratorSpec
    extends AnyFlatSpec
    with should.Matchers
    with SparkTestSession
    with BeforeAndAfterEach {

  import spark.implicits._

  override protected def beforeEach(): Unit = {
    super.beforeEach()
    CallLog.clear()
  }

  private def metricsOf(runId: String): Seq[String] =
    Delta
      .readOrEmpty[RunMetric](Tables.ops("run_metrics"))
      .filter(_.runId == runId)
      .map(_.stage)
      .collect()
      .toSeq
      .sorted

  /** source -> middle -> last, with the given results. */
  private def chain(
      source: StageResult,
      middle: StageResult = StageResult(4L, 3L, 1L),
      lastAlways: Boolean = false
  ): Seq[Registered] =
    Seq(
      registered(new FakeStage("source", result = source)),
      registered(new FakeStage("middle", result = middle), after = Seq("source")),
      registered(
        new FakeStage("last", result = StageResult(3L, 3L, 0L)),
        after = Seq("middle"),
        always = lastAlways
      )
    )

  behavior of "Orchestrator.run"

  it should "do no work and say so when a run has no new data" in {
    val report = Orchestrator.run(chain(source = idle), testContext(Cadence.Daily))
    report.outcomes.map(_._1) shouldBe Seq("source", "middle", "last")
    report.outcomes.map(_._2).collect { case Ran(result, _) => result } shouldBe Seq(idle)
    report.outcomes.map(_._2).tail shouldBe Seq(Skipped, Skipped)
    report.didWork shouldBe false
    report.failure shouldBe None
    report.cadence shouldBe Cadence.Daily
    CallLog.calls shouldBe List("source")
    Main.summary(report).last shouldBe "No new data: nothing to do."
  }

  it should "run downstream when upstream did work" in {
    val report = Orchestrator.run(chain(source = StageResult(10L, 9L, 1L)), testContext())
    CallLog.calls shouldBe List("source", "middle", "last")
    report.outcomes.map(_._2).forall(_.isInstanceOf[Ran]) shouldBe true
    report.didWork shouldBe true
  }

  it should "skip a stage whose upstream ran but found nothing, and what follows it" in {
    val report = Orchestrator.run(chain(source = StageResult(10L, 9L, 1L), middle = idle), testContext())
    CallLog.calls shouldBe List("source", "middle")
    report.outcomes.last shouldBe ("last" -> Skipped)
  }

  it should "run an always stage despite an idle upstream" in {
    Orchestrator.run(chain(source = idle, lastAlways = true), testContext())
    CallLog.calls shouldBe List("source", "last")
  }

  it should "run everything when forced" in {
    val report = Orchestrator.run(chain(source = idle), testContext(), force = true)
    CallLog.calls shouldBe List("source", "middle", "last")
    report.outcomes.map(_._2).forall(_.isInstanceOf[Ran]) shouldBe true
  }

  it should "stop at the first failing stage, so a stage after it is never run" in {
    val plan = Seq(
      registered(new FakeStage("first", result = StageResult(2L, 2L, 0L))),
      registered(
        new FakeStage("second", failure = Some("checks failed: 3 duplicated keys")),
        after = Seq("first")
      ),
      registered(new FakeStage("third"), after = Seq("second")),
      registered(new FakeStage("unrelated"))
    )
    val report = Orchestrator.run(plan, testContext())
    CallLog.calls shouldBe List("first", "second")
    report.outcomes.map(_._1) shouldBe Seq("first", "second")
    report.failure shouldBe Some(("second", "checks failed: 3 duplicated keys"))
    report.outcomes.head._2 shouldBe a[Ran]
    Main.summary(report).last shouldBe "Run stopped at second. Later stages were not run."
  }

  it should "record each stage once: a metrics row for every stage that ran and none for a skipped or failed one" in {
    val plan = Seq(
      registered(new FakeStage("ran.one", result = StageResult(2L, 2L, 0L))),
      registered(new FakeStage("ran.two", result = idle), after = Seq("ran.one")),
      registered(new FakeStage("skipped"), after = Seq("ran.two")),
      registered(new FakeStage("zz.failed", failure = Some("boom")))
    )
    val ctx = testContext()
    Orchestrator.run(plan, ctx)
    metricsOf(ctx.runId) shouldBe Seq("ran.one", "ran.two")
  }

  it should "stop the run with the hook's message when a hook refuses a stage" in {
    val plan =
      Seq(registered(new FakeStage("first")), registered(new FakeStage("second"), after = Seq("first")))
    val hooks = Seq(new FakeHook("gate", refuse = Set("first")))
    val report = Orchestrator.run(plan, testContext(), hooks)
    report.failure shouldBe Some(("first", "hook gate: refused first"))
    CallLog.calls shouldBe List("first", "hook:gate:first")
  }

  it should "call every hook after every stage that ran when none refuses" in {
    val plan =
      Seq(registered(new FakeStage("first")), registered(new FakeStage("second"), after = Seq("first")))
    val report = Orchestrator.run(plan, testContext(), Seq(new FakeHook("one"), new FakeHook("two")))
    report.failure shouldBe None
    CallLog.calls shouldBe List(
      "first",
      "hook:one:first",
      "hook:two:first",
      "second",
      "hook:one:second",
      "hook:two:second"
    )
  }

  it should "give run totals equal to the sum of the stage results" in {
    val report = Orchestrator.run(chain(source = StageResult(10L, 9L, 1L)), testContext())
    report.totals shouldBe StageResult(17L, 15L, 2L)
    Main.summary(report).last shouldBe "total: in=17 out=15 rejected=2"
  }

  it should "carry the plan's warnings into the report" in {
    val report = Orchestrator.run(chain(source = idle), testContext(), warnings = Seq("something to know"))
    report.warnings shouldBe Seq("something to know")
    Main.summary(report) should contain("warning: something to know")
  }

  behavior of "Orchestrator.program"

  it should "do nothing until it is given a run context" in {
    val program = Orchestrator.program(chain(source = StageResult(10L, 9L, 1L)), Nil, force = false)
    CallLog.calls shouldBe empty
    program.run(testContext()).map(_.map(_._1)) shouldBe Right(Vector("source", "middle", "last"))
    CallLog.calls shouldBe List("source", "middle", "last")
  }
}
