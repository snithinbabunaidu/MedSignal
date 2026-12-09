package medsignal.backtest.asof

import com.typesafe.config.ConfigFactory
import medsignal.clean.cases.CaseStage
import medsignal.common.{Cadence, Delta, Settings, SparkTestSession, StageResult, Tables}
import medsignal.labeltext.labeled.LabeledStatus
import medsignal.run.StageRegistry
import medsignal.signals.counts.{EventCounts, EventCountsStage}
import medsignal.signals.signal.{PairTable, PairTables, Signal, SignalBuilder, SignalSettings, SignalStage}
import medsignal.stats.{Disproportionality, TwoByTwo}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class AsOfSignalsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import AsOfFixture._
  import spark.implicits._

  private lazy val settings = SignalSettings.load(Settings.config)

  /** The count tables the long way: G1's functions on the clean tables. */
  private def counted(q: Option[String]) = {
    val cases = q.map(AsOfInputs.cases(Cases.toDS(), _)).getOrElse(Cases.toDS())
    (
      EventCounts.eventStats(
        cases,
        CaseDrugs.toDS(),
        CaseReactions.toDS(),
        CaseOutcomes.toDS(),
        Formulary.toDS()
      ),
      EventCounts.drugTotals(cases, CaseDrugs.toDS()),
      EventCounts.reactionTotals(cases, CaseReactions.toDS()),
      EventCounts.quarterTotals(cases)
    )
  }

  private lazy val inputs: CountInputs = {
    val (stats, drugTotals, reactionTotals, quarterTotals) = counted(None)
    val quarterOf = Cases.map(c => c.caseid -> c.quarter).toMap
    CountInputs(
      stats,
      drugTotals,
      reactionTotals,
      quarterTotals,
      CaseIndications.map(i => DatedIndication(i.caseid, i.rxcui, i.term, quarterOf(i.caseid))).toDS(),
      Formulary.toDS()
    )
  }

  private lazy val labels = LabelInputs(LabelVersions, Sections.toDS(), Reactions.toDS(), Extracted)

  private def history(q: String): Seq[SignalHistory] =
    AsOfSignals.build(q, inputs, Some(labels), settings, FirstQuarter).collect().toSeq

  private def d1t1(q: String): Option[SignalHistory] = history(q).find(s => s.rxcui == D1 && s.term == T1)

  private def pairs(tables: org.apache.spark.sql.Dataset[PairTable]): Set[PairTable] = tables.collect().toSet

  behavior of "AsOfSignals"

  it should "not have D1 with T1 as of 2020Q2, and have it as a candidate as of 2020Q3" in {
    d1t1("2020Q1") shouldBe None
    d1t1("2020Q2") shouldBe None
    val q3 = d1t1("2020Q3").getOrElse(fail("no row as of 2020Q3"))
    Disproportionality.isCandidate(TwoByTwo(q3.a, q3.b, q3.c, q3.d)) shouldBe true
    q3.firstFlaggedQuarter shouldBe Some("2020Q3")
    q3.triageStatus shouldBe Signal.Open
  }

  it should "use only cases up to the quarter for the counts" in {
    val q2 = pairs(AsOfSignals.pairTables("2020Q2", inputs)).find(p => p.rxcui == D1 && p.term == T1)
    q2.map(p => (p.a, p.b, p.c, p.d)) shouldBe Some((1L, 5L, 3L, 21L))
    d1t1("2020Q3").map(s => (s.a, s.b, s.c, s.d)) shouldBe Some((5L, 7L, 3L, 30L))
    d1t1("2020Q4").map(s => (s.a, s.b, s.c, s.d)) shouldBe Some((8L, 10L, 4L, 38L))
    // the two serious cases of 2020Q3 are counted then, the death of 2020Q4 only later
    d1t1("2020Q3").map(_.seriousShare) shouldBe Some(2.0 / 5.0)
    d1t1("2020Q4").map(_.seriousShare) shouldBe Some(3.0 / 8.0)
  }

  it should "give prefix counts equal to a G1 run on the clean tables filtered to the quarter" in {
    Seq("2020Q2", "2020Q3").foreach { q =>
      val (stats, drugTotals, reactionTotals, quarterTotals) = counted(Some(q))
      val longWay = PairTables.build(stats, drugTotals, reactionTotals, quarterTotals, Formulary.toDS())
      pairs(AsOfSignals.pairTables(q, inputs)) shouldBe pairs(longWay)
      pairs(longWay) should not be empty
    }
  }

  it should "show D1 with T1 unlabeled as of 2020Q3 and labeled as of 2020Q4" in {
    val q3 = d1t1("2020Q3").getOrElse(fail("no row as of 2020Q3"))
    // the version of February is in effect; it does not list T1
    (q3.labeledStatus, q3.decidingSetId, q3.decidingVersion, q3.passage) shouldBe
      ((LabeledStatus.Unlabeled, Some("set1"), Some(1), None))
    val q4 = d1t1("2020Q4").getOrElse(fail("no row as of 2020Q4"))
    (q4.labeledStatus, q4.decidingSetId, q4.decidingVersion, q4.passage) shouldBe
      ((LabeledStatus.Labeled, Some("set1"), Some(2), Some(T1Passage)))
  }

  it should "leave no_label when there are no label inputs, or the label of that day is not extracted" in {
    val without = AsOfSignals.build("2020Q4", inputs, None, settings, FirstQuarter).collect()
    without.map(_.labeledStatus).toSet shouldBe Set(LabeledStatus.NoLabel)
    val notExtracted = labels.copy(extracted = Set(("set1", 2)))
    AsOfSignals
      .build("2020Q3", inputs, Some(notExtracted), settings, FirstQuarter)
      .collect()
      .map(_.labeledStatus)
      .toSet shouldBe Set(LabeledStatus.NoLabel)
  }

  it should "have one row per rxcui, term and quarter" in {
    val all = Quarters2020.flatMap(history)
    all.map(s => (s.rxcui, s.term, s.asOfQuarter)).distinct.length shouldBe all.length
    all.map(_.asOfQuarter).distinct shouldBe Seq("2020Q3", "2020Q4")
  }

  it should "equal a direct build of signals and labeled status in the latest quarter" in {
    val (stats, drugTotals, reactionTotals, quarterTotals) = counted(None)
    val direct = SignalBuilder.build(
      PairTables.build(stats, drugTotals, reactionTotals, quarterTotals, Formulary.toDS()),
      stats,
      drugTotals,
      reactionTotals,
      quarterTotals,
      CaseIndications.toDS(),
      settings,
      FirstQuarter
    )
    val (references, _) = LabeledStatus.references(LabelVersions.toDS(), Sections.toDS())
    val changed = LabeledStatus.changed(direct, references, Reactions, Extracted).collect().toSeq
    val expected =
      direct.collect().toSeq.map(s => changed.find(c => c.rxcui == s.rxcui && c.term == s.term).getOrElse(s))

    history("2020Q4").toSet shouldBe expected.map(SignalHistory.fromSignal(_, "2020Q4")).toSet
    expected should not be empty
  }

  behavior of "AsOfStage"

  private def withEvaluation[A](body: => A): A = {
    System.setProperty("medsignal.evaluation.enabled", "true")
    System.setProperty("medsignal.faers.firstQuarter", FirstQuarter)
    ConfigFactory.invalidateCaches()
    try body
    finally {
      System.clearProperty("medsignal.evaluation.enabled")
      System.clearProperty("medsignal.faers.firstQuarter")
      ConfigFactory.invalidateCaches()
    }
  }

  private def seed(): Unit = {
    val (stats, drugTotals, reactionTotals, quarterTotals) = counted(None)
    Delta.overwrite(Cases.toDS(), CaseStage.path)
    Delta.overwrite(CaseIndications.toDS(), Tables.clean("case_indication"))
    Delta.overwrite(Formulary.toDS(), Tables.raw("formulary"))
    Delta.overwrite(stats, EventCountsStage.StatsPath)
    Delta.overwrite(drugTotals, EventCountsStage.DrugTotalsPath)
    Delta.overwrite(reactionTotals, EventCountsStage.ReactionTotalsPath)
    Delta.overwrite(quarterTotals, EventCountsStage.QuarterTotalsPath)
  }

  it should "do nothing when evaluation is disabled" in {
    seed()
    (new AsOfStage).run(testContext()) shouldBe StageResult(0L, 0L, 0L)
    Delta.exists(AsOfStage.Path) shouldBe false
  }

  it should "write every quarter once, and the newest quarter as today's signals" in {
    seed()
    val first = withEvaluation((new AsOfStage).run(testContext()))
    val again = withEvaluation((new AsOfStage).run(testContext()))

    // 60 cases by the last quarter; D1 with T1 in 2020Q3 and in 2020Q4
    first shouldBe StageResult(rowsIn = 60L, rowsOut = 2L, rowsRejected = 0L)
    again shouldBe first
    val stored = Delta.read[SignalHistory](AsOfStage.Path)
    stored.map(s => (s.rxcui, s.term, s.asOfQuarter)).collect().toSet shouldBe
      Set((D1, T1, "2020Q3"), (D1, T1, "2020Q4"))
    // this data folder has no label tables, so the status stays no_label
    stored.map(_.labeledStatus).distinct().collect().toSeq shouldBe Seq(LabeledStatus.NoLabel)

    withEvaluation {
      Delta.overwrite(SignalStage.signals(SignalStage.pairTables, settings), SignalStage.Path)
    }
    AsOfStage.differences(stored, Delta.read[Signal](SignalStage.Path), "2020Q4") shouldBe ((0L, 0L))
    AsOfStage.differences(stored, Delta.read[Signal](SignalStage.Path), "2020Q3") should not be ((0L, 0L))
  }

  it should "build only the quarters between fromQuarter and toQuarter when they are set" in {
    AsOfStage.quarters("2020Q4", "2020Q1") shouldBe Quarters2020
    System.setProperty("medsignal.backtest.fromQuarter", "2020Q2")
    System.setProperty("medsignal.backtest.toQuarter", "2020Q3")
    ConfigFactory.invalidateCaches()
    try AsOfStage.quarters("2020Q4", "2020Q1") shouldBe Seq("2020Q2", "2020Q3")
    finally {
      System.clearProperty("medsignal.backtest.fromQuarter")
      System.clearProperty("medsignal.backtest.toQuarter")
      ConfigFactory.invalidateCaches()
    }
  }

  it should "be registered for the full cadence" in {
    val registered = StageRegistry.load().map(_.find(_.stage.name == "backtest.asof"))
    registered.map(_.map(_.stage.getClass.getSimpleName)) shouldBe Right(Some("AsOfStage"))
    registered.map(_.map(_.stage.cadences)) shouldBe Right(Some(Set[Cadence](Cadence.Full)))
  }
}
