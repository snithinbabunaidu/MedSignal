package medsignal.incremental.faers

import io.delta.tables.DeltaTable
import medsignal.clean.cases.Case
import medsignal.common.{Cadence, Delta, Reject, RunContext, RunManifest, StageResult, StageRunner, Tables}
import medsignal.identity.{DrugIdentity, DrugXref}
import medsignal.raw.faers.FaersRawStage
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** The tests of the first group share one data folder and run in order: three quarters are loaded, a second
  * run finds nothing, and the last quarter is repeated as after a crash.
  */
class FaersIncrementalStageSpec extends AnyFlatSpec with should.Matchers with IncrementalFixture {

  import spark.implicits._

  private val scenario = "scenario"

  private def quarterly(asOf: Option[String] = None): StageResult =
    new FaersIncrementalStage().run(testContext(Cadence.Quarterly, asOf))

  private def caseVersion(): Long =
    DeltaTable.forPath(spark, Tables.clean("case")).history(1).select($"version").as[Long].head()

  private def cleanTables(): Map[String, Seq[String]] = snapshot().filter { case (table, _) =>
    table.startsWith("clean/")
  }

  /** The three quarters loaded one after the other, without the rebuild of the result tables. */
  private lazy val loaded: (RunContext, List[QuarterOutcome]) = inDataDir(scenario) {
    prepare()
    quarters.foreach(arrive)
    val ctx = testContext(Cadence.Quarterly)
    (ctx, FaersIncrementalStage.loadQuarters(ctx, FaersIncrementalStage.pendingQuarters(ctx)))
  }

  behavior of "FaersIncrementalStage"

  it should "report what each quarter did" in {
    loaded._2 shouldBe List(
      // the first names: METFORMIN, ASPIRIN, ZZDRUG
      QuarterOutcome(
        "2023Q1",
        demoRows = 10L,
        merged = 10L,
        replaced = 0L,
        deleted = 0L,
        newStrings = 3L,
        rejects = 0L
      ),
      // case 109 comes again as version 2; case 108 is on the deleted list; one DRUG line is malformed
      QuarterOutcome("2023Q2", 9L, 9L, 1L, 1L, 0L, 1L),
      // case 110 comes as an older version and is ignored; case 203 comes again with the same version; case 204
      // is deleted; GLUCOPHAGE and NEWBRAND X are new
      QuarterOutcome("2023Q3", 10L, 9L, 1L, 1L, 2L, 0L)
    )
  }

  it should "leave the merged cases, the new names and the parse rejects in their tables" in inDataDir(
    scenario
  ) {
    val runId = loaded._1.runId
    val cases = Delta.read[Case](Tables.clean("case")).collect()
    cases should have length 24
    cases.map(_.caseid).toSet should contain noneOf (108L, 204L)
    cases.filter(_.caseid == 109L).map(_.caseversion) shouldBe Array(2)
    cases.filter(_.caseid == 110L).map(_.caseversion) shouldBe Array(2)
    Delta.read[DrugXref](DrugIdentity.path).filter(_.rawName == "GLUCOPHAGE").map(_.rxcui).collect() shouldBe
      Array(Some("6809"))
    val rejects = Delta.read[Reject](Tables.ops("rejects")).filter(_.runId == runId).collect()
    rejects.map(r => (r.file, r.line, r.reason)) shouldBe Array(
      ("2023Q2/DRUG.txt", 12L, "expected 20 fields, found 3")
    )
    RunManifest.loaded("incremental.faers") shouldBe quarters.toSet
    RunManifest.watermark("incremental.faers") shouldBe Some("2023Q3")
  }

  it should "do nothing on a second run with no new quarter" in inDataDir(scenario) {
    loaded._2 should have length 3
    val before = cleanTables()
    val version = caseVersion()
    quarterly() shouldBe StageResult(0L, 0L, 0L)
    caseVersion() shouldBe version
    cleanTables() shouldBe before
  }

  it should "not duplicate rows when a quarter is repeated after a crash" in inDataDir(scenario) {
    loaded._2 should have length 3
    val before = cleanTables()
    // as if the run had stopped just before recording the last quarter
    DeltaTable
      .forPath(spark, Tables.ops("run_manifest"))
      .delete($"source" === "incremental.faers" && $"unit" === "2023Q3")
    RunManifest.loaded("incremental.faers") shouldBe Set("2023Q1", "2023Q2")
    quarterly() shouldBe StageResult(10L, 9L, 0L, Some("2023Q3"))
    cleanTables() shouldBe before
    RunManifest.loaded("incremental.faers") shouldBe quarters.toSet
    // this run did rebuild the result tables
    snapshot()("results/Signal") should not be empty
  }

  it should "limit the pending quarters to the as-of quarter" in inDataDir("as-of") {
    prepare()
    quarters.foreach(arrive)
    FaersIncrementalStage.pendingQuarters(testContext(Cadence.Quarterly, Some("2023Q2"))) shouldBe
      Seq("2023Q1", "2023Q2")
    FaersIncrementalStage.pendingQuarters(testContext(Cadence.Quarterly, Some("2022Q4"))) shouldBe empty
    FaersIncrementalStage.pendingQuarters(testContext(Cadence.Quarterly)) shouldBe quarters
    quarterly(asOf = Some("2022Q4")) shouldBe StageResult(0L, 0L, 0L)
  }

  it should "record the quarters of a full rebuild as done, and then find nothing to load" in inDataDir(
    "baseline"
  ) {
    prepare()
    quarters.take(2).foreach(arrive)
    // the raw load stands for the whole full rebuild here: the baseline is the quarters in raw
    new FaersRawStage().run(testContext(Cadence.Full))
    RunManifest.loaded("incremental.faers") shouldBe empty
    new FaersIncrementalStage().run(testContext(Cadence.Full)) shouldBe StageResult(0L, 0L, 0L)
    RunManifest.loaded("incremental.faers") shouldBe Set("2023Q1", "2023Q2")
    quarterly() shouldBe StageResult(0L, 0L, 0L)
    // the next quarter arrives and is the only one pending
    arrive("2023Q3")
    FaersIncrementalStage.pendingQuarters(testContext(Cadence.Quarterly)) shouldBe Seq("2023Q3")
  }

  it should "be registered as incremental.faers for the quarterly and full cadences" in {
    val stage = StageRunner.load("incremental.faers")
    stage.map(_.name) shouldBe Right("incremental.faers")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Quarterly, Cadence.Full))
  }

  behavior of "NewQuarters"

  it should "list the downloaded quarters that are not done, oldest first" in {
    NewQuarters.pending(
      Set("2024Q3", "2024Q1", "2024Q2"),
      inRaw = Set("2024Q1"),
      done = Set("2024Q1")
    ) shouldBe
      Seq("2024Q2", "2024Q3")
    // a quarter that is in raw but not done still has to be merged
    NewQuarters.pending(Set("2024Q1", "2024Q2"), inRaw = Set("2024Q1", "2024Q2"), done = Set.empty) shouldBe
      Seq("2024Q1", "2024Q2")
    NewQuarters.pending(Set("2024Q1"), Set("2024Q1"), Set("2024Q1")) shouldBe empty
  }

  it should "keep only the quarters up to the as-of quarter" in {
    NewQuarters.upTo(Some("2024Q2"), Seq("2024Q1", "2024Q2", "2024Q3")) shouldBe Seq("2024Q1", "2024Q2")
    NewQuarters.upTo(None, Seq("2024Q1", "2024Q3")) shouldBe Seq("2024Q1", "2024Q3")
  }

  it should "take every quarter in raw that is not done as covered by a full rebuild" in {
    NewQuarters.baseline(inRaw = Set("2024Q2", "2024Q1"), done = Set("2024Q1")) shouldBe Seq("2024Q2")
  }
}
