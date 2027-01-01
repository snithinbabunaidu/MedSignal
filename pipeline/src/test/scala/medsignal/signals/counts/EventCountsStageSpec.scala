package medsignal.signals.counts

import com.typesafe.config.ConfigFactory
import medsignal.clean.casedetail.{CaseDrug, CaseOutcome, CaseReaction}
import medsignal.clean.caseprofile.{CaseProfile, CaseProfileStage}
import medsignal.clean.cases.Case
import medsignal.common.{Cadence, Delta, RunMetric, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class EventCountsStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val partitionsKey = "medsignal.casedetail.shufflePartitions"

  /** The fixtures are a few rows, so the stage runs with a handful of shuffle partitions here. */
  override protected def beforeAll(): Unit = {
    super.beforeAll()
    System.setProperty(partitionsKey, "3")
    ConfigFactory.invalidateCaches()
  }

  override protected def afterAll(): Unit =
    try {
      System.clearProperty(partitionsKey)
      ConfigFactory.invalidateCaches()
    } finally super.afterAll()

  private val drugA = "100"
  private val drugB = "200"

  private def aCase(caseid: Long, quarter: String): Case =
    Case(caseid, caseid * 10 + 1, 1, quarter, None, dateIsPartial = false, None, None, None, None)

  private val cases = Seq(aCase(1, "2024Q1"), aCase(2, "2024Q1"), aCase(3, "2024Q2"), aCase(4, "2024Q2"))
  private val drugs =
    Seq(
      CaseDrug(1, drugA, "PS"),
      CaseDrug(2, drugA, "PS"),
      CaseDrug(2, drugB, "SS"),
      CaseDrug(3, drugA, "SS"),
      CaseDrug(4, drugB, "PS")
    )
  private val reactions = Seq(
    CaseReaction(1, "NAUSEA"),
    CaseReaction(2, "NAUSEA"),
    CaseReaction(2, "RASH"),
    CaseReaction(3, "NAUSEA"),
    CaseReaction(4, "RASH")
  )
  private val outcomes = Seq(CaseOutcome(2, "DE"), CaseOutcome(2, "HO"), CaseOutcome(3, "HO"))
  private val formulary = Seq(FormularyDrug(drugA, "drug a", "Hospital common", "test"))

  /** Writes the inputs and runs the stage through the runner, once for the suite. */
  private lazy val first: (String, StageResult) = {
    Delta.overwrite(cases.toDS(), Tables.clean("case"))
    Delta.overwrite(drugs.toDS(), Tables.clean("case_drug"))
    Delta.overwrite(reactions.toDS(), Tables.clean("case_reaction"))
    Delta.overwrite(outcomes.toDS(), Tables.clean("case_outcome"))
    Delta.overwrite(formulary.toDS(), Tables.raw("formulary"))
    val ctx = testContext(Cadence.Full)
    (ctx.runId, StageRunner.run(new EventCountsStage(), ctx))
  }

  behavior of "EventCountsStage"

  it should "return the cases read and the AdverseEventStat rows written" in {
    first._2 shouldBe StageResult(4L, 3L, 0L)
  }

  it should "write the four tables" in {
    first._2.rowsOut shouldBe 3L
    Delta.read[AdverseEventStat](EventCountsStage.StatsPath).collect().toSet shouldBe Set(
      AdverseEventStat(drugA, "NAUSEA", "2024Q1", 2L, 1L, 1L, 2L),
      AdverseEventStat(drugA, "NAUSEA", "2024Q2", 1L, 1L, 0L, 3L),
      AdverseEventStat(drugA, "RASH", "2024Q1", 1L, 1L, 1L, 1L)
    )
    Delta.read[DrugQuarterTotal](EventCountsStage.DrugTotalsPath).collect().toSet shouldBe Set(
      DrugQuarterTotal(drugA, "2024Q1", 2L),
      DrugQuarterTotal(drugA, "2024Q2", 1L),
      DrugQuarterTotal(drugB, "2024Q1", 1L),
      DrugQuarterTotal(drugB, "2024Q2", 1L)
    )
    Delta.read[ReactionQuarterTotal](EventCountsStage.ReactionTotalsPath).collect().toSet shouldBe Set(
      ReactionQuarterTotal("NAUSEA", "2024Q1", 2L),
      ReactionQuarterTotal("NAUSEA", "2024Q2", 1L),
      ReactionQuarterTotal("RASH", "2024Q1", 1L),
      ReactionQuarterTotal("RASH", "2024Q2", 1L)
    )
    Delta.read[QuarterTotal](EventCountsStage.QuarterTotalsPath).collect().toSet shouldBe
      Set(QuarterTotal("2024Q1", 2L), QuarterTotal("2024Q2", 2L))
  }

  it should "write AdverseEventStat with the columns of its case class" in {
    first._2.rowsOut shouldBe 3L
    val written = spark.read.format("delta").load(EventCountsStage.StatsPath).schema
    written.map(f => (f.name, f.dataType)) shouldBe
      Encoders.product[AdverseEventStat].schema.map(f => (f.name, f.dataType))
  }

  it should "have its metrics row written by the runner" in {
    val runId = first._1
    val metrics = Delta
      .read[RunMetric](Tables.ops("run_metrics"))
      .filter(m => m.runId == runId && m.stage == "signals.counts")
      .collect()
    metrics.map(m => (m.rowsIn, m.rowsOut, m.rowsRejected)) shouldBe Array((4L, 3L, 0L))
  }

  it should "give the same tables when run again" in {
    first._2.rowsOut shouldBe 3L
    val before = Delta.read[AdverseEventStat](EventCountsStage.StatsPath).collect().toSet
    new EventCountsStage().run(testContext(Cadence.Quarterly)) shouldBe StageResult(4L, 3L, 0L)
    Delta.read[AdverseEventStat](EventCountsStage.StatsPath).collect().toSet shouldBe before
  }

  it should "be registered as signals.counts for the full cadence only" in {
    val stage = StageRunner.load("signals.counts")
    stage.map(_.name) shouldBe Right("signals.counts")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Full))
  }

  it should "fail when the input counts a drug twice in a case" in {
    first._2.rowsOut shouldBe 3L
    Delta.overwrite((drugs :+ CaseDrug(1, drugA, "SS")).toDS(), Tables.clean("case_drug"))
    val failure =
      try intercept[IllegalStateException](new EventCountsStage().run(testContext(Cadence.Full)))
      finally Delta.overwrite(drugs.toDS(), Tables.clean("case_drug"))
    failure.getMessage shouldBe "signals.counts: the counts do not reconcile: " +
      "1 drugs whose DrugQuarterTotal sum differs from their distinct cases in case_drug"
  }

  // last in the suite: it rebuilds the tables with a profile in place
  it should "leave a case listing 30 drugs or more out of the counts and count it apart" in {
    first._2.rowsOut shouldBe 3L
    Delta.overwrite(
      Seq(CaseProfile(1, None, 29L), CaseProfile(2, Some("TEVA"), 30L)).toDS(),
      CaseProfileStage.Path
    )
    StageRunner.run(new EventCountsStage(), testContext(Cadence.Full))
    Delta.read[AdverseEventStat](EventCountsStage.StatsPath).collect().toSet shouldBe Set(
      AdverseEventStat(drugA, "NAUSEA", "2024Q1", 1L, 0L, 0L, 1L),
      AdverseEventStat(drugA, "NAUSEA", "2024Q2", 1L, 1L, 0L, 2L)
    )
    Delta.read[SetAsidePair](EventCountsStage.SetAsidePath).collect().toSet shouldBe Set(
      SetAsidePair(drugA, "NAUSEA", 1L),
      SetAsidePair(drugA, "RASH", 1L)
    )
    Delta.read[SetAsideTotal](EventCountsStage.SetAsideTotalPath).collect().toSeq shouldBe
      Seq(SetAsideTotal(SetAside.ManyDrugs, 1L))
  }
}
