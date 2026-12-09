package medsignal.advanced.interactions

import com.typesafe.config.ConfigFactory
import medsignal.common.{Cadence, Delta, SparkTestSession, StageResult, Tables}
import medsignal.run.StageRegistry
import medsignal.signals.counts.EventCountsStage
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class InteractionStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import InteractionFixture._
  import spark.implicits._

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    Delta.overwrite(Cases.toDS(), Tables.clean("case"))
    Delta.overwrite(CaseDrugs.toDS(), Tables.clean("case_drug"))
    Delta.overwrite(CaseReactions.toDS(), Tables.clean("case_reaction"))
    Delta.overwrite(Formulary.toDS(), Tables.raw("formulary"))
    Delta.overwrite(Stats.toDS(), EventCountsStage.StatsPath)
    Delta.overwrite(DrugTotals.toDS(), EventCountsStage.DrugTotalsPath)
    Delta.overwrite(ReactionTotals.toDS(), EventCountsStage.ReactionTotalsPath)
    Delta.overwrite(QuarterTotals.toDS(), EventCountsStage.QuarterTotalsPath)
  }

  private def withEvaluation[A](enabled: Boolean)(body: => A): A = {
    System.setProperty("medsignal.evaluation.enabled", enabled.toString)
    ConfigFactory.invalidateCaches()
    try body
    finally {
      System.clearProperty("medsignal.evaluation.enabled")
      ConfigFactory.invalidateCaches()
    }
  }

  behavior of "InteractionStage"

  it should "do nothing unless evaluation is enabled" in {
    withEvaluation(enabled = false) {
      (new InteractionStage).run(testContext()) shouldBe StageResult(0L, 0L, 0L)
    }
    (new InteractionStage).run(testContext()) shouldBe StageResult(0L, 0L, 0L)
    Delta.exists(InteractionStage.Path) shouldBe false
  }

  it should "write the table and find the same candidates both ways" in {
    val result = withEvaluation(enabled = true)((new InteractionStage).run(testContext()))

    result shouldBe StageResult(rowsIn = CaseDrugs.length.toLong, rowsOut = 4L, rowsRejected = 0L)
    val stored = Delta.read[InteractionSignal](InteractionStage.Path)
    stored.map(s => (s.rxcuiA, s.rxcuiB, s.term)).collect().toSet shouldBe
      Set((A, B, T), (A, B, Nausea), (B, C, U), (B, C, Nausea))
    InteractionStage.joinKeys(stored) shouldBe Set((A, B, T))
  }

  it should "skip the graph search when compareWithMotif is off" in {
    // two rows pass the chi-square screen: one pair edge and two single-drug edges each
    InteractionStage.build.graph.map(g => (g.edges, g.triangles)) shouldBe Some((6L, 1L))
    System.setProperty("medsignal.interactions.compareWithMotif", "false")
    ConfigFactory.invalidateCaches()
    try {
      val run = InteractionStage.build
      run.graph shouldBe None
      (run.interactionRows, run.joinCandidates) shouldBe ((4L, 1L))
    } finally {
      System.clearProperty("medsignal.interactions.compareWithMotif")
      ConfigFactory.invalidateCaches()
    }
  }

  it should "be registered for the full cadence" in {
    val registered = StageRegistry.load().map(_.find(_.stage.name == "advanced.interactions"))
    registered.map(_.map(_.stage.getClass.getSimpleName)) shouldBe Right(Some("InteractionStage"))
    registered.map(_.map(_.stage.cadences)) shouldBe Right(Some(Set[Cadence](Cadence.Full)))
  }
}
