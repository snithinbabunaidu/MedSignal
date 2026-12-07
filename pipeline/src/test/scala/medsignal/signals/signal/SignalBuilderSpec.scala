package medsignal.signals.signal

import com.typesafe.config.ConfigFactory
import medsignal.clean.casedetail.CaseIndication
import medsignal.common.{
  Cadence,
  Delta,
  RunMetric,
  Settings,
  SparkTestSession,
  StageResult,
  StageRunner,
  Tables
}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{
  AdverseEventStat,
  DrugQuarterTotal,
  EventCountsStage,
  QuarterTotal,
  ReactionQuarterTotal
}
import medsignal.stats.{Disproportionality, TwoByTwo}
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

class SignalBuilderSpec
    extends AnyFlatSpec
    with should.Matchers
    with SparkTestSession
    with ScalaCheckDrivenPropertyChecks {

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

  private val drug = "100"
  private val other = "200"
  private val formulary = Seq(FormularyDrug(drug, "drug one", "Hospital common", "test"))

  private val quarters = Seq("2024Q1", "2024Q2", "2024Q3", "2024Q4", "2025Q1", "2025Q2", "2025Q3", "2025Q4")
  private val last = quarters.last

  // 80,000 cases in all; 800 with the drug
  private val totalQ = quarters.map(QuarterTotal(_, 10000L))
  private val drugQ =
    quarters.map(DrugQuarterTotal(drug, _, 100L)) ++ quarters.map(DrugQuarterTotal(other, _, 50L))
  private val reacQ =
    quarters.map(ReactionQuarterTotal("NAUSEA", _, 200L)) ++ // 1,600: with 80 for the drug, PRR about 5
      quarters.map(
        ReactionQuarterTotal("RASH", _, 500L)
      ) ++ // 4,000: with 5 for the drug, far below the screen
      Seq(
        ReactionQuarterTotal("RARE", last, 5L), // every case of it has the drug: c = 0
        ReactionQuarterTotal("HEADACHE", last, 20L) // 5 of 20 with the drug, all in the last quarter
      )
  private val stat =
    quarters.zipWithIndex.map { case (q, i) =>
      AdverseEventStat(drug, "NAUSEA", q, 10L, 5L, 1L, 10L * (i + 1))
    } ++
      Seq(
        AdverseEventStat(drug, "RASH", "2024Q1", 5L, 0L, 0L, 5L),
        AdverseEventStat(drug, "RARE", last, 5L, 5L, 0L, 5L),
        AdverseEventStat(drug, "HEADACHE", last, 5L, 0L, 0L, 5L)
      )
  private val indications =
    (1L to 3L).map(CaseIndication(_, drug, "NAUSEA")) ++ (4L to 5L).map(CaseIndication(_, drug, "HEADACHE"))

  private val defaults = SignalSettings(
    minPrr = 2.0,
    minChiSquare = 4.0,
    minCases = 3L,
    growthCap = 1.0,
    seriousWeight = 0.0,
    growthWeight = 0.0,
    spikeMinCases = 5L,
    spikeRatio = 3.0,
    indicationMinCases = 3L
  )

  private def pairs =
    PairTables.build(stat.toDS(), drugQ.toDS(), reacQ.toDS(), totalQ.toDS(), formulary.toDS())

  private def signals(settings: SignalSettings): Seq[Signal] =
    SignalBuilder
      .build(
        pairs,
        stat.toDS(),
        drugQ.toDS(),
        reacQ.toDS(),
        totalQ.toDS(),
        indications.toDS(),
        settings,
        "2014Q3"
      )
      .collect()
      .toSeq
      .sortBy(_.term)

  private lazy val built: Seq[Signal] = signals(defaults)

  behavior of "SignalBuilder.build"

  it should "write only the pairs that pass the screen" in {
    pairs.collect().map(_.term).toSet shouldBe Set("NAUSEA", "RASH", "RARE", "HEADACHE")
    built.map(s => (s.rxcui, s.term)) shouldBe Seq((drug, "HEADACHE"), (drug, "NAUSEA"))
  }

  it should "carry the 2x2 table and the statistics of the statistics library" in {
    val nausea = built.filter(_.term == "NAUSEA").head
    (nausea.a, nausea.b, nausea.c, nausea.d) shouldBe ((80L, 720L, 1520L, 77680L))
    val t = TwoByTwo(80L, 720L, 1520L, 77680L)
    Some(nausea.prr) shouldBe Disproportionality.prr(t)
    Some(nausea.chiSquare) shouldBe Disproportionality.chiSquare(t)
    Some(nausea.ror) shouldBe Disproportionality.ror(t)
    Some((nausea.rorLower, nausea.rorUpper)) shouldBe Disproportionality.rorInterval(t)
    nausea.prr shouldBe 5.21 +- 0.01
    nausea.seriousShare shouldBe 0.5
  }

  it should "store a score equal to Score.score of its stored components" in {
    built should not be empty
    built.foreach { s =>
      withClue(s.term)(
        s.score shouldBe Score.of(s.a, s.b, s.c, s.d, s.seriousShare, s.growth4q, defaults.weights)
      )
    }
    // by default the score is IC025 alone
    val headache = built.filter(_.term == "HEADACHE").head
    val ic025 = Disproportionality.ic025(TwoByTwo(headache.a, headache.b, headache.c, headache.d))
    headache.score shouldBe ic025
    // HEADACHE has no serious case and all of its growth is capped: at full weight, one doubling above IC025
    headache.seriousShare shouldBe 0.0
    headache.growth4q shouldBe 5.0
    val weighted =
      signals(defaults.copy(seriousWeight = 1.0, growthWeight = 1.0)).filter(_.term == "HEADACHE").head
    weighted.score shouldBe (ic025 + 1.0) +- 1e-12
  }

  it should "compute the trend of each signal over the quarters" in {
    val nausea = built.filter(_.term == "NAUSEA").head
    val headache = built.filter(_.term == "HEADACHE").head
    (nausea.growth4q, nausea.spikeFlag, nausea.firstFlaggedQuarter) shouldBe ((0.0, false, Some("2024Q1")))
    (headache.spikeFlag, headache.firstFlaggedQuarter) shouldBe ((true, Some(last)))
  }

  it should "set the indication flag only with three cases" in {
    built.map(s => s.term -> s.indicationFlag) shouldBe Seq("HEADACHE" -> false, "NAUSEA" -> true)
  }

  it should "set the defaults for the label and triage columns" in {
    built.map(s => (s.labeledStatus, s.triageStatus)).distinct shouldBe Seq(("no_label", "open"))
    built.foreach { s =>
      (s.decidingSetId, s.decidingVersion, s.passage, s.sectionsSearched) shouldBe ((
        None,
        None,
        None,
        Seq.empty
      ))
    }
  }

  it should "take its thresholds from the settings" in {
    // HEADACHE has 5 cases
    signals(defaults.copy(minCases = 10L)).map(_.term) shouldBe Seq("NAUSEA")
    signals(defaults.copy(minPrr = 10.0)).map(_.term) shouldBe Seq("HEADACHE")
    signals(defaults.copy(indicationMinCases = 2L)).map(_.indicationFlag) shouldBe Seq(true, true)
    signals(defaults.copy(spikeMinCases = 6L)).map(_.spikeFlag) shouldBe Seq(false, false)
  }

  it should "have a unique primary key" in {
    built.map(s => (s.rxcui, s.term)).distinct should have length built.length.toLong
  }

  it should "leave out, and count, a pair whose odds ratio is not defined" in {
    val extreme = pairs.collect().filter(SignalBuilder.isExtreme(_, defaults))
    extreme.map(p => (p.term, p.a, p.c)) shouldBe Array(("RARE", 5L, 0L))
    extreme.exists(SignalBuilder.screened(_, defaults)) shouldBe false
  }

  it should "count cases before the first loaded quarter as known by that quarter" in {
    val background = Background.of(
      "2024Q3",
      totalQ,
      drugQ.filter(_.rxcui == drug)
    )
    background.quarters shouldBe quarters.drop(2)
    val candidate = Candidate(
      drug,
      "NAUSEA",
      80L,
      720L,
      1520L,
      77680L,
      40L,
      quarters.map(QuarterCases(_, 10L)),
      quarters.map(QuarterCases(_, 200L)),
      0L
    )
    val signal = SignalBuilder.signalOf(candidate, background, defaults)
    // the pair already passed in 2024Q1, which is now part of 2024Q3
    signal.flatMap(_.firstFlaggedQuarter) shouldBe Some("2024Q3")
    signal.map(_.a) shouldBe Some(80L)
  }

  behavior of "SignalSettings"

  it should "agree with isCandidate under the defaults" in {
    val cell = Gen.choose(0L, 3000L)
    forAll(cell, cell, cell, cell) { (a, b, c, d) =>
      val t = TwoByTwo(a, b, c, d)
      defaults.passes(t) shouldBe Disproportionality.isCandidate(t)
    }
  }

  it should "load its defaults from the configuration" in {
    SignalSettings.load(Settings.config) shouldBe defaults
    val changed =
      ConfigFactory.parseString("medsignal.signals.screen.minCases = 10").withFallback(Settings.config)
    SignalSettings.load(changed).minCases shouldBe 10L
  }

  behavior of "SignalStage"

  /** Writes the count tables, the indications and the formulary, and a Signal table left by an earlier run
    * whose label and triage columns hold other values.
    */
  private lazy val stageRun: (String, StageResult) = {
    Delta.overwrite(stat.toDS(), EventCountsStage.StatsPath)
    Delta.overwrite(drugQ.toDS(), EventCountsStage.DrugTotalsPath)
    Delta.overwrite(reacQ.toDS(), EventCountsStage.ReactionTotalsPath)
    Delta.overwrite(totalQ.toDS(), EventCountsStage.QuarterTotalsPath)
    Delta.overwrite(indications.toDS(), Tables.clean("case_indication"))
    Delta.overwrite(formulary.toDS(), Tables.raw("formulary"))
    val earlier =
      built.map(_.copy(labeledStatus = "labeled", passage = Some("old"), triageStatus = "dismiss")) :+
        built.head.copy(term = "GONE", triageStatus = "escalate")
    Delta.overwrite(earlier.toDS(), SignalStage.Path)
    val ctx = testContext(Cadence.Full)
    (ctx.runId, StageRunner.run(new SignalStage(), ctx))
  }

  it should "return the pair tables built and the signals written" in {
    stageRun._2 shouldBe StageResult(4L, 2L, 0L)
  }

  it should "rebuild the table in full with the default label and triage columns" in {
    stageRun._2.rowsOut shouldBe 2L
    val written = Delta.read[Signal](SignalStage.Path).collect().toSeq.sortBy(_.term)
    written shouldBe built
    written.map(s => (s.labeledStatus, s.triageStatus, s.passage)).distinct shouldBe Seq(
      ("no_label", "open", None)
    )
  }

  it should "have its metrics row written by the runner, and be registered" in {
    val runId = stageRun._1
    val metrics = Delta
      .read[RunMetric](Tables.ops("run_metrics"))
      .filter(m => m.runId == runId && m.stage == "signals.signal")
      .collect()
    metrics.map(m => (m.rowsIn, m.rowsOut, m.rowsRejected)) shouldBe Array((4L, 2L, 0L))
    val stage = StageRunner.load("signals.signal")
    stage.map(_.name) shouldBe Right("signals.signal")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Quarterly, Cadence.Full))
  }
}
