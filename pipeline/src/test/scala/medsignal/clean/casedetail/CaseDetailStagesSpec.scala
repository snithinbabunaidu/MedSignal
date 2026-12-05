package medsignal.clean.casedetail

import medsignal.clean.cases.Case
import medsignal.common.{
  Cadence,
  Delta,
  Reject,
  RunContext,
  RunMetric,
  SparkTestSession,
  Stage,
  StageResult,
  StageRunner,
  Tables
}
import medsignal.identity.{DrugIdentity, DrugXref}
import medsignal.raw.faers.{FaersDrug, FaersIndi, FaersOutc, FaersReac}
import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class CaseDetailStagesSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val partitionsKey = "medsignal.casedetail.shufflePartitions"

  /** The fixtures are a few rows, so the stages run with a handful of shuffle partitions here. */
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

  private val aspirin = "1191"
  private val metformin = "6809"
  private val canagliflozin = "1373458"
  private val q = "2024Q1"

  private def kept(caseid: Long, primaryid: Long): Case =
    Case(caseid, primaryid, 1, q, None, dateIsPartial = false, None, None, None, None)

  private val cases = Seq(kept(100, 1002), kept(200, 2001), kept(300, 3001))

  private val xref = Seq(
    DrugXref("ASPIRIN", Some(aspirin), "exact", 0.90),
    DrugXref("METFORMIN", Some(metformin), "exact", 0.90),
    DrugXref("INVOKAMET", Some(canagliflozin), "prod_ai", 0.95),
    DrugXref("INVOKAMET", Some(metformin), "prod_ai", 0.95),
    DrugXref("XYZZY", None, "none", 0.0)
  )

  private val drugs = Seq(
    FaersDrug(1001, 100, 1, "PS", "ASPIRIN", None, q), // superseded version of case 100
    FaersDrug(1002, 100, 1, "PS", "METFORMIN", None, q),
    FaersDrug(1002, 100, 2, "SS", "Metformin", None, q),
    FaersDrug(1002, 100, 3, "C", "ASPIRIN", None, q),
    FaersDrug(2001, 200, 1, "PS", "INVOKAMET", None, q),
    FaersDrug(2001, 200, 2, "SS", "XYZZY", None, q),
    FaersDrug(3001, 300, 1, "SS", "ASPIRIN", None, q)
  )

  private val reactions = Seq(
    FaersReac(1001, 100, "Rash", q),
    FaersReac(1002, 100, "nausea", q),
    FaersReac(1002, 100, "Nausea ", q),
    FaersReac(2001, 200, "Ketoacidosis", q),
    FaersReac(3001, 300, " ", q)
  )

  private val outcomes = Seq(
    FaersOutc(1002, 100, "HO", q),
    FaersOutc(1002, 100, "HO", q),
    FaersOutc(2001, 200, "DE", q),
    FaersOutc(2001, 200, "ZZ", q),
    FaersOutc(1001, 100, "LT", q)
  )

  private val indications = Seq(
    FaersIndi(1002, 100, 1, "Type 2 diabetes mellitus", q),
    FaersIndi(1002, 100, 3, "Pain", q),
    FaersIndi(2001, 200, 1, "Type 2 diabetes mellitus", q),
    FaersIndi(2001, 200, 2, "Product used for unknown indication", q),
    FaersIndi(1001, 100, 1, "Superseded", q)
  )

  private final case class Run(ctx: RunContext, results: Map[String, StageResult])

  private val stages: Seq[Stage] =
    Seq(new CaseDrugStage(), new CaseReactionStage(), new CaseOutcomeStage(), new CaseIndicationStage())

  /** Writes the inputs and runs the four stages through the runner, once for the suite. */
  private lazy val first: Run = {
    Delta.overwrite(cases.toDS(), Tables.clean("case"))
    Delta.overwrite(xref.toDS(), DrugIdentity.path)
    Delta.overwrite(drugs.toDS(), Tables.raw("faers_drug"), Seq("quarter"))
    Delta.overwrite(reactions.toDS(), Tables.raw("faers_reac"), Seq("quarter"))
    Delta.overwrite(outcomes.toDS(), Tables.raw("faers_outc"), Seq("quarter"))
    Delta.overwrite(indications.toDS(), Tables.raw("faers_indi"), Seq("quarter"))
    val ctx = testContext(Cadence.Full)
    Run(ctx, stages.map(stage => stage.name -> StageRunner.run(stage, ctx)).toMap)
  }

  behavior of "the case detail stages"

  it should "return current rows in, rows out and rejects for each table" in {
    first.results shouldBe Map(
      // 6 current drug rows; the XYZZY suspect row is unresolved
      "clean.case_drug" -> StageResult(6L, 4L, 1L),
      // 4 current reaction rows; one empty term
      "clean.case_reaction" -> StageResult(4L, 2L, 1L),
      // 4 current outcome rows; one unknown code
      "clean.case_outcome" -> StageResult(4L, 2L, 1L),
      // 4 current indication rows; the one for XYZZY has no ingredient
      "clean.case_indication" -> StageResult(4L, 4L, 0L)
    )
  }

  it should "write case_drug unique on caseid and rxcui" in {
    first.results should have size 4
    val rows = Delta.read[CaseDrug](Tables.clean("case_drug")).collect()
    rows.toSet shouldBe Set(
      CaseDrug(100L, metformin, "PS"),
      CaseDrug(200L, canagliflozin, "PS"),
      CaseDrug(200L, metformin, "PS"),
      CaseDrug(300L, aspirin, "SS")
    )
    rows.map(r => (r.caseid, r.rxcui)).distinct should have length rows.length.toLong
  }

  it should "write case_reaction unique on caseid and term" in {
    first.results should have size 4
    val rows = Delta.read[CaseReaction](Tables.clean("case_reaction")).collect()
    rows.toSet shouldBe Set(CaseReaction(100L, "NAUSEA"), CaseReaction(200L, "KETOACIDOSIS"))
    rows should have length 2
  }

  it should "write case_outcome unique on caseid and outcome" in {
    first.results should have size 4
    val rows = Delta.read[CaseOutcome](Tables.clean("case_outcome")).collect()
    rows.toSet shouldBe Set(CaseOutcome(100L, "HO"), CaseOutcome(200L, "DE"))
    rows should have length 2
  }

  it should "write case_indication unique on caseid, rxcui and term" in {
    first.results should have size 4
    val rows = Delta.read[CaseIndication](Tables.clean("case_indication")).collect()
    rows.toSet shouldBe Set(
      CaseIndication(100L, metformin, "TYPE 2 DIABETES MELLITUS"),
      CaseIndication(100L, aspirin, "PAIN"),
      CaseIndication(200L, canagliflozin, "TYPE 2 DIABETES MELLITUS"),
      CaseIndication(200L, metformin, "TYPE 2 DIABETES MELLITUS")
    )
    rows should have length 4
  }

  it should "write the rejects of the reaction and outcome stages, and none for unresolved drugs" in {
    val runId = first.ctx.runId
    val rejects = Delta.read[Reject](Tables.ops("rejects")).filter(_.runId == runId).collect()
    rejects.map(r => (r.source, r.file, r.line, r.raw, r.reason)).toSet shouldBe Set(
      ("faers", "raw.faers_reac", 0L, "3001: ", "empty reaction term"),
      ("faers", "raw.faers_outc", 0L, "2001:ZZ", "unknown outcome code")
    )
  }

  it should "only hold cases that are in clean.case" in {
    first.results should have size 4
    val known = cases.map(_.caseid).toSet
    Seq("case_drug", "case_reaction", "case_outcome", "case_indication").foreach { table =>
      val ids =
        spark.read.format("delta").load(Tables.clean(table)).select($"caseid").as[Long].collect().toSet
      withClue(table)(ids.subsetOf(known) shouldBe true)
    }
  }

  it should "have one metrics row per stage, written by the runner" in {
    val runId = first.ctx.runId
    val metrics = Delta
      .read[RunMetric](Tables.ops("run_metrics"))
      .filter(_.runId == runId)
      .collect()
      .map(m => m.stage -> StageResult(m.rowsIn, m.rowsOut, m.rowsRejected))
      .toMap
    metrics shouldBe first.results
  }

  it should "give the same tables when run again" in {
    first.results should have size 4
    val ctx = testContext(Cadence.Quarterly)
    stages.map(stage => stage.name -> stage.run(ctx)).toMap shouldBe first.results
    Delta.read[CaseDrug](Tables.clean("case_drug")).count() shouldBe 4L
    Delta.read[CaseReaction](Tables.clean("case_reaction")).count() shouldBe 2L
  }

  behavior of "LargeJoins"

  it should "set its shuffle settings while the body runs and put the session's own back afterwards" in {
    val shuffle = "spark.sql.shuffle.partitions"
    val coalesce = "spark.sql.adaptive.coalescePartitions.enabled"
    val before = (spark.conf.get(shuffle), spark.conf.getOption(coalesce))
    LargeJoins.partitions shouldBe 3
    val inside = LargeJoins(spark)((spark.conf.get(shuffle), spark.conf.get(coalesce)))
    inside shouldBe (("3", "false"))
    (spark.conf.get(shuffle), spark.conf.getOption(coalesce)) shouldBe before
    intercept[IllegalStateException](LargeJoins(spark)(throw new IllegalStateException("stage failed")))
    (spark.conf.get(shuffle), spark.conf.getOption(coalesce)) shouldBe before
  }

  behavior of "the case detail stage files"

  it should "be registered under the four stage names for the quarterly and full cadences" in {
    Seq("clean.case_drug", "clean.case_reaction", "clean.case_outcome", "clean.case_indication").foreach {
      stageName =>
        val stage = StageRunner.load(stageName)
        withClue(stageName) {
          stage.map(_.name) shouldBe Right(stageName)
          stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Quarterly, Cadence.Full))
        }
    }
  }
}
