package medsignal.run

import java.util.concurrent.atomic.AtomicReference

import medsignal.common.{Cadence, SparkTestSession}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class MainSpec extends AnyFlatSpec with should.Matchers with SparkTestSession with BeforeAndAfterEach {

  private val printed = new AtomicReference(Vector.empty[String])

  override protected def beforeEach(): Unit = {
    super.beforeEach()
    CallLog.clear()
    printed.set(Vector.empty)
  }

  /** Stages from a fixture folder, no hooks, the test session, and the console captured. */
  private def environment(stages: String, hooks: String = "C1/no-hooks"): Main.Environment =
    Main.Environment(
      stagesFolder = stages,
      hooksFolder = hooks,
      print = line => { printed.updateAndGet(lines => lines :+ line); () },
      session = _ => spark,
      stopSessionWhenDone = false
    )

  private def output: String = printed.get().mkString("\n")

  behavior of "Main.parseArguments"

  it should "read the cadence and the options" in {
    Main.parseArguments(Seq("run", "daily")) shouldBe Right(
      Main.Arguments(Cadence.Daily, None, force = false, dryRun = false)
    )
    Main.parseArguments(Seq("run", "quarterly", "--as-of", "2024Q3", "--force", "--dry-run")) shouldBe
      Right(Main.Arguments(Cadence.Quarterly, Some("2024Q3"), force = true, dryRun = true))
  }

  it should "reject anything else" in {
    Main.parseArguments(Seq.empty).isLeft shouldBe true
    Main.parseArguments(Seq("daily")).isLeft shouldBe true
    Main.parseArguments(Seq("run", "daily", "--fast")).isLeft shouldBe true
    Main.parseArguments(Seq("run", "daily", "--as-of")).isLeft shouldBe true
  }

  behavior of "Main.execute"

  it should "reject an unknown cadence with exit code 1" in {
    Main.execute(Seq("run", "monthly"), environment("C1/stages-basic")) shouldBe 1
    output should (include("monthly") and include(Main.usage))
    CallLog.calls shouldBe empty
  }

  it should "call no stage on a dry run, and print the plan" in {
    Main.execute(Seq("run", "full", "--dry-run"), environment("C1/stages-basic")) shouldBe 0
    CallLog.calls shouldBe empty
    printed.get().tail.take(3) shouldBe Vector(
      "  1. basic.alpha",
      "  2. basic.beta (after basic.alpha)",
      "  3. basic.gamma (after basic.beta) [always]"
    )
    output should include("warning: basic.gamma: 'after' names 'not.registered'")
  }

  it should "return 0 and say there is nothing to do on an idle run" in {
    Main.execute(Seq("run", "daily"), environment("C1/stages-basic")) shouldBe 0
    CallLog.calls shouldBe List("basic.alpha", "basic.gamma")
    printed.get().last shouldBe "No new data: nothing to do."
    output should include regex """basic\.beta\s+skipped"""
  }

  it should "run a skipped stage when forced" in {
    Main.execute(Seq("run", "daily", "--force"), environment("C1/stages-basic")) shouldBe 0
    CallLog.calls shouldBe List("basic.alpha", "basic.beta", "basic.gamma")
    printed.get().last shouldBe "total: in=5 out=5 rejected=0"
  }

  it should "return 2 when a stage fails" in {
    Main.execute(Seq("run", "full"), environment("C1/stages-failing")) shouldBe 2
    CallLog.calls shouldBe List("fail.first")
    output should include regex """fail\.first\s+failed\s+boom"""
    printed.get().last shouldBe "Run stopped at fail.first. Later stages were not run."
  }

  it should "return 2 when a hook refuses a stage" in {
    Main.execute(Seq("run", "daily"), environment("C1/stages-basic", hooks = "C1/hooks-basic")) shouldBe 2
    output should include("hook test.refuse: refused basic.alpha")
  }

  it should "return 1 for a registration error and for a cycle, before any stage runs" in {
    Main.execute(Seq("run", "full"), environment("C1/stages-badclass")) shouldBe 1
    Main.execute(Seq("run", "full"), environment("C1/stages-cycle")) shouldBe 1
    output should (include("bad.missing.conf") and include("cycle.one") and include("cycle.two"))
    CallLog.calls shouldBe empty
  }
}
