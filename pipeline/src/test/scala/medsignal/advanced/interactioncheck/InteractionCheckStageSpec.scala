package medsignal.advanced.interactioncheck

import com.typesafe.config.ConfigFactory
import medsignal.advanced.interactions.InteractionStage
import medsignal.common.{Delta, StageResult, Tables}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class InteractionCheckStageSpec extends AnyFlatSpec with should.Matchers with V5Fixture {

  import spark.implicits._

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    Delta.overwrite(signals, InteractionStage.Path)
    Delta.overwrite(formulary.toDS(), Tables.raw("formulary"))
    Delta.overwrite(sections, Tables.raw("label_section"))
    Delta.overwrite(versions, Tables.clean("label_version"))
  }

  private def withEvaluation[A](body: => A): A = {
    System.setProperty("medsignal.evaluation.enabled", "true")
    ConfigFactory.invalidateCaches()
    try body
    finally {
      System.clearProperty("medsignal.evaluation.enabled")
      ConfigFactory.invalidateCaches()
    }
  }

  behavior of "InteractionCheckStage"

  it should "do nothing unless evaluation is enabled" in {
    (new InteractionCheckStage).run(testContext()) shouldBe StageResult(0L, 0L, 0L)
    Delta.exists(InteractionCheckStage.Path) shouldBe false
  }

  it should "write the top pairs and both random samples" in {
    val result = withEvaluation((new InteractionCheckStage).run(testContext()))

    val stored = Delta.read[InteractionCheck](InteractionCheckStage.Path).collect().toSeq
    result shouldBe StageResult(stored.size.toLong, stored.size.toLong, 0L)
    stored.filter(_.sample == InteractionCheck.Top).map(r => (r.rxcuiA, r.rxcuiB)).toSet shouldBe
      Set((drugB, warfarin), (drugA, warfarin))
    // 10 formulary pairs, 2 of them in the top list
    stored.count(_.sample == InteractionCheck.RandomFormulary) shouldBe 8
    stored.filter(_.sample == InteractionCheck.RandomCoReported).map(r => (r.rxcuiA, r.rxcuiB)).toSet shouldBe
      Set((drugA, drugB), (drugC, drugD))
    stored.filter(_.sample == InteractionCheck.Top).forall(_.confirmed) shouldBe true
  }

  it should "report each sample and the ratios without infinity" in {
    val lines = InteractionCheckStage.report(
      Seq(
        CheckSummary("top", 50, 40, 20, Some(0.5), Some(0.6)),
        CheckSummary("random_formulary", 1000, 300, 0, Some(0.0), Some(0.1)),
        CheckSummary("random_coreported", 1000, 500, 50, Some(0.1), Some(0.2))
      )
    )
    lines.head shouldBe "top: 50 pairs, 40 checkable, 20 confirmed, rate 50.0% (95% CI 35.2% to 64.8%), class or name 60.0%"
    lines should contain(
      "ratio top / random_formulary: undefined (0 of 300 random_formulary pairs confirmed)"
    )
    lines should contain("ratio top / random_coreported: 5.00")
    lines.mkString should not include "Infinity"
  }
}
