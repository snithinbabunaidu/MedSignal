package medsignal.advanced.classeffect

import com.typesafe.config.ConfigFactory
import medsignal.backtest.asof.AsOfStage
import medsignal.common.{Cadence, Delta, SparkTestSession, StageResult, Tables}
import medsignal.raw.reference.warnings.FdaWarning
import medsignal.run.StageRegistry
import medsignal.signals.counts.EventCountsStage
import medsignal.signals.signal.SignalStage
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ClassEffectStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import ClassEffectFixture._
  import spark.implicits._

  private val Signals = Seq(
    signal(S1, T1, Unlabeled),
    signal(S2, T1, Unlabeled),
    signal(S3, T1, Labeled),
    signal(S1, T2, Unlabeled),
    signal(O1, T1, Unlabeled)
  )

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    Delta.overwrite(Cases.toDS(), Tables.clean("case"))
    Delta.overwrite(CaseDrugs.toDS(), Tables.clean("case_drug"))
    Delta.overwrite(CaseReactions.toDS(), Tables.clean("case_reaction"))
    Delta.overwrite(Formulary.toDS(), Tables.raw("formulary"))
    Delta.overwrite(ReactionTotals.toDS(), EventCountsStage.ReactionTotalsPath)
    Delta.overwrite(QuarterTotals.toDS(), EventCountsStage.QuarterTotalsPath)
    Delta.overwrite(Signals.toDS(), SignalStage.Path)
  }

  private def withProperties[A](properties: (String, String)*)(body: => A): A = {
    properties.foreach { case (name, value) => System.setProperty(name, value) }
    ConfigFactory.invalidateCaches()
    try body
    finally {
      properties.foreach { case (name, _) => System.clearProperty(name) }
      ConfigFactory.invalidateCaches()
    }
  }

  private val Enabled: (String, String) = "medsignal.evaluation.enabled" -> "true"

  private def stored: Seq[ClassSignal] = Delta.read[ClassSignal](ClassEffectStage.Path).collect().toSeq

  behavior of "ClassEffectStage"

  it should "do nothing unless evaluation is enabled" in {
    (new ClassEffectStage).run(testContext()) shouldBe StageResult(0L, 0L, 0L)
    Delta.exists(ClassEffectStage.Path) shouldBe false
  }

  it should "write today's class signals when the history tables are missing" in {
    val result = withProperties(Enabled)((new ClassEffectStage).run(testContext()))

    result shouldBe StageResult(rowsIn = Signals.length.toLong, rowsOut = 1L, rowsRejected = 0L)
    stored.map(s => (s.drugClass, s.term, s.rxcuis, s.a, s.b, s.c, s.d, s.firstFlaggedQuarter)) shouldBe
      Seq((Sglt2, T1, Seq(S1, S2), 11L, 5L, 5L, 19L, None))
  }

  it should "fill the first flagged quarter and compare the warnings when the history exists" in {
    val past = for {
      q <- Seq(Q2, Q3)
      drug <- Seq(S1, S2)
    } yield history(drug, T1, q, Unlabeled)
    Delta.overwrite(past.toDS(), AsOfStage.Path, Seq("asOfQuarter"))
    Delta.overwrite(
      Seq(
        warning("W1", FdaWarning.Class, Sglt2, Seq(T1), "2021-02-01"),
        warning("W2", FdaWarning.Drug, S1, Seq(T1), "2021-02-01")
      ).toDS(),
      Tables.raw("fda_warning")
    )

    withProperties(Enabled)((new ClassEffectStage).run(testContext())) shouldBe
      StageResult(Signals.length.toLong, 1L, 0L)
    // the members were flagged from 2020Q2, the pooled table passes from 2020Q3
    stored.map(_.firstFlaggedQuarter) shouldBe Seq(Some(Q3))

    val done = ClassEffectStage.withCounts(Rule)(ClassEffectStage.evaluate(_, Rule))
    done.missing shouldBe empty
    done.firstFlagged shouldBe Some(Seq((Sglt2, T1, Q3)))
    done.warnings shouldBe Some(
      Seq(ClassWarningResult("W1", Sglt2, T1, "2021Q1", Some(Q3), Some(2), flaggedBefore = true))
    )
    ClassEffectStage.summaryLine(done, Rule) should include(
      "1 of 1 class-scope warnings flagged before the FDA"
    )
  }

  it should "read its rule from the settings" in {
    Delta.overwrite(
      Seq(signal(S1, T1, Unlabeled), signal(S2, T1, NoLabel)).toDS(),
      SignalStage.Path
    )
    try {
      withProperties(Enabled)((new ClassEffectStage).run(testContext())).rowsOut shouldBe 0L
      withProperties(Enabled, "medsignal.classeffect.countNoLabel" -> "true")(
        (new ClassEffectStage).run(testContext())
      ).rowsOut shouldBe 1L
      withProperties(
        Enabled,
        "medsignal.classeffect.countNoLabel" -> "true",
        "medsignal.classeffect.minDrugs" -> "3"
      )(
        (new ClassEffectStage).run(testContext())
      ).rowsOut shouldBe 0L
    } finally Delta.overwrite(Signals.toDS(), SignalStage.Path)
  }

  it should "load the defaults of its settings file" in {
    ClassEffectSettings.load(medsignal.common.Settings.config) shouldBe
      ClassEffectSettings(minDrugs = 2, countNoLabel = false, excludeClasses = Seq("Hospital common"))
  }

  it should "be registered for the quarterly and the full cadence" in {
    val registered = StageRegistry.load().map(_.find(_.stage.name == "advanced.classeffect"))
    registered.map(_.map(_.stage.getClass.getSimpleName)) shouldBe Right(Some("ClassEffectStage"))
    registered.map(_.map(_.stage.cadences)) shouldBe Right(
      Some(Set[Cadence](Cadence.Quarterly, Cadence.Full))
    )
  }
}
