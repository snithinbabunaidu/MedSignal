package medsignal.advanced.ranking

import medsignal.backtest.asof.SignalHistory
import medsignal.common.SparkTestSession
import medsignal.raw.reference.warnings.FdaWarning
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ExamplesSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import RankingFixture._
  import spark.implicits._

  private def build(
      history: Seq[SignalHistory] = History,
      warnings: Seq[FdaWarning] = Warnings,
      countNoLabel: Boolean = false
  ): Seq[SourcedExample] =
    Examples
      .build(history.toDS(), warnings, Formulary, Horizon, Rule.copy(countNoLabel = countNoLabel))
      .collect()
      .toSeq

  private lazy val built: Seq[SourcedExample] = build()

  private def of(rxcui: String, term: String): Option[SourcedExample] =
    built.find(s => s.example.rxcui == rxcui && s.example.term == term)

  behavior of "Examples.build"

  it should "give one example per pair at its first unlabeled candidate quarter" in {
    built.map(s => (s.example.rxcui, s.example.term, s.example.quarter)).sorted shouldBe Seq(
      (A1, "T1", "2016Q1"),
      (A1, "T4", "2016Q3"),
      (A1, "T6", "2020Q1"),
      (A2, "T1", "2016Q1"),
      (A2, "T5", "2018Q3"),
      (A2, "T6", "2020Q2"),
      // two cases in 2016Q4 do not pass the screen
      (A2, "T9", "2017Q2"),
      (B1, "T1", "2016Q2"),
      (B1, "T2", "2017Q1"),
      (B1, "T7", "2020Q3"),
      (B1, "T8", "2021Q3")
    )
    // labeled from its first row: never an unlabeled candidate
    of(A1, "T3") shouldBe None
  }

  it should "use only rows up to that quarter for the features" in {
    // the row of 2018Q1 has 100,000 cases; the example is the row of 2016Q3 with ten
    of(A1, "T4").map(_.example.logCases).getOrElse(0.0) shouldBe math.log1p(10.0) +- 1e-12
    of(A1, "T1").map(e => (e.example.rorLower, e.example.score)) shouldBe Some((9.0, 4.0))
    of(A1, "T1").map(e => (e.example.prr, e.example.chiSquare)) shouldBe Some(
      (math.log1p(9.9), math.log1p(70.0))
    )
    of(A1, "T1").map(e =>
      (e.example.seriousShare, e.example.growth4q, e.example.indicationFlag, e.example.spikeFlag)
    ) shouldBe
      Some((0.5, 0.25, 1.0, 0.0))
  }

  it should "label 1 when the pair is labeled within the horizon" in {
    of(A1, "T1").map(s => (s.example.label, s.becameLabeled, s.warned)) shouldBe Some((1.0, true, false))
    of(A1, "T6").map(s => (s.example.label, s.becameLabeled, s.warned)) shouldBe Some((1.0, true, false))
  }

  it should "label 0 when the pair is labeled after the horizon" in {
    // flagged in 2016Q2, labeled in 2019Q1: eleven quarters later
    of(B1, "T1").map(s => (s.example.label, s.becameLabeled)) shouldBe Some((0.0, false))
    of(A2, "T1").map(_.example.label) shouldBe Some(0.0)
  }

  it should "label 1 for a matching FDA warning in the window" in {
    of(B1, "T2").map(s => (s.example.label, s.becameLabeled, s.warned, s.warnedBefore)) shouldBe
      Some((1.0, false, true, false))
    build(warnings = Seq.empty)
      .find(s => s.example.rxcui == B1 && s.example.term == "T2")
      .map(_.example.label) shouldBe
      Some(0.0)
  }

  it should "mark a pair the FDA warned about before it was flagged, and not label it" in {
    of(A2, "T5").map(s => (s.example.label, s.warned, s.warnedBefore)) shouldBe Some((0.0, false, true))
    built.count(_.warnedBefore) shouldBe 1
  }

  it should "count the other drugs of the class flagged in that quarter as classPeers" in {
    of(A1, "T1").map(_.example.classPeers) shouldBe Some(1.0)
    of(A2, "T1").map(_.example.classPeers) shouldBe Some(1.0)
    // B1 is alone in its class
    of(B1, "T1").map(_.example.classPeers) shouldBe Some(0.0)
    // A2 is flagged for T6 one quarter after A1: not a peer in 2020Q1
    of(A1, "T6").map(_.example.classPeers) shouldBe Some(0.0)
  }

  it should "take a candidate with no label as an example only when the settings say so" in {
    val history = Seq(row(A1, "T1", "2016Q1", NoLabel), row(A1, "T1", "2016Q2", Unlabeled))
    build(history).map(_.example.quarter) shouldBe Seq("2016Q2")
    build(history, countNoLabel = true).map(_.example.quarter) shouldBe Seq("2016Q1")
  }

  behavior of "Examples.inWindow"

  it should "take the quarters after the flag up to the horizon" in {
    Examples.inWindow("2016Q1", 8, "2016Q2") shouldBe true
    Examples.inWindow("2016Q1", 8, "2018Q1") shouldBe true
    Examples.inWindow("2016Q1", 8, "2018Q2") shouldBe false
    // the quarter of the flag itself, and anything before it, is not a later outcome
    Examples.inWindow("2016Q1", 8, "2016Q1") shouldBe false
    Examples.inWindow("2016Q1", 8, "2015Q4") shouldBe false
    Examples.inWindow("2016Q1", 8, "not a quarter") shouldBe false
  }

  behavior of "Examples.warningQuarters"

  it should "give the quarters of the warnings about each pair" in {
    val warnings = Seq(
      warning("W1", FdaWarning.Class, ClassA, Seq("T1"), "2018-05-10"),
      warning("W2", FdaWarning.Drug, A1, Seq("T1", "T2"), "2017-01-20")
    )
    Examples.warningQuarters(warnings, Formulary) shouldBe Map(
      (A1, "T1") -> Seq("2017Q1", "2018Q2"),
      (A2, "T1") -> Seq("2018Q2"),
      (A1, "T2") -> Seq("2017Q1")
    )
  }
}
