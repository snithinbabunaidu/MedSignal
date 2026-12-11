package medsignal.advanced.classeffect

import medsignal.backtest.asof.SignalHistory
import medsignal.common.SparkTestSession
import medsignal.signals.signal.Signal
import medsignal.stats.TwoByTwo
import org.apache.spark.sql.Dataset
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ClassEffectsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import ClassEffectFixture._
  import spark.implicits._

  private lazy val counts: Dataset[ClassQuarterCount] = ClassCounts
    .byQuarter(
      Cases.toDS(),
      CaseDrugs.toDS(),
      CaseReactions.toDS(),
      Formulary.toDS(),
      ReactionTotals.toDS(),
      QuarterTotals.toDS()
    )
    .collect()
    .toSeq
    .toDS()

  private def current(
      signals: Seq[Signal],
      settings: ClassEffectSettings = Rule,
      pooled: Dataset[ClassQuarterCount] = counts
  ): Seq[ClassSignal] =
    ClassEffects.current(signals.toDS(), Formulary.toDS(), pooled, settings).collect().toSeq

  private def firstFlagged(
      rows: Seq[SignalHistory],
      pooled: Dataset[ClassQuarterCount] = counts,
      settings: ClassEffectSettings = Rule
  ): Set[(String, String, String)] =
    ClassEffects.firstFlagged(rows.toDS(), Formulary.toDS(), pooled, settings).collect().toSet

  behavior of "ClassEffects.current"

  it should "give a class signal for two unlabeled candidates in one class" in {
    val found = current(Seq(signal(S1, T1, Unlabeled), signal(S2, T1, Unlabeled)))

    found.map(s => (s.drugClass, s.term, s.drugsFlagged, s.a, s.b, s.c, s.d)) shouldBe
      Seq((Sglt2, T1, 2, 11L, 5L, 5L, 19L))
    found.map(_.firstFlaggedQuarter) shouldBe Seq(None)
    // prr = (11/16) / (5/24); ror = (11 * 19) / (5 * 5); chi-square = 40 * (184 - 20)^2 / (16 * 24 * 16 * 24)
    found.map(_.prr).head shouldBe 3.3 +- 1e-9
    found.map(_.ror).head shouldBe 8.36 +- 1e-9
    found.map(_.chiSquare).head shouldBe 7.2960 +- 1e-3
    found.map(s => s.rorLower < s.ror && s.ror < s.rorUpper) shouldBe Seq(true)
  }

  it should "give none for one flagged drug" in {
    current(Seq(signal(S1, T1, Unlabeled))) shouldBe empty
    // the second drug has too few cases to pass the screen on its own table
    current(Seq(signal(S1, T1, Unlabeled), signal(S2, T1, Unlabeled, a = 2L))) shouldBe empty
  }

  it should "not count a labeled member" in {
    current(Seq(signal(S1, T1, Unlabeled), signal(S3, T1, Labeled))) shouldBe empty
    current(Seq(signal(S1, T1, Unlabeled), signal(S2, T1, Unlabeled), signal(S3, T1, Labeled)))
      .map(s => (s.drugsFlagged, s.rxcuis)) shouldBe Seq((2, Seq(S1, S2)))
  }

  it should "not combine members of different classes" in {
    current(Seq(signal(S1, T1, Unlabeled), signal(O1, T1, Unlabeled))) shouldBe empty
  }

  it should "give none when the pooled table fails the screen" in {
    // up to 2020Q2 the pooled table is a = 6, b = 5, c = 4, d = 10: a PRR of 1.91
    val early = counts.filter(_.quarter <= Q2)
    current(Seq(signal(S1, T1, Unlabeled), signal(S2, T1, Unlabeled)), pooled = early) shouldBe empty
  }

  it should "sort the rxcuis and report three drugs in the class" in {
    val found = current(Seq(signal(S3, T1, Unlabeled), signal(S1, T1, Unlabeled), signal(S2, T1, Unlabeled)))
    found.map(s => (s.rxcuis, s.drugsFlagged, s.drugsInClass)) shouldBe Seq((Seq(S1, S2, S3), 3, 3))
  }

  it should "count a member with no label only when the settings say so" in {
    val signals = Seq(signal(S1, T1, Unlabeled), signal(S2, T1, NoLabel))
    current(signals) shouldBe empty
    current(signals, Rule.copy(countNoLabel = true)).map(_.rxcuis) shouldBe Seq(Seq(S1, S2))
  }

  it should "leave out an excluded class and honour minDrugs" in {
    val signals = Seq(signal(S1, T1, Unlabeled), signal(S2, T1, Unlabeled))
    current(signals, Rule.copy(excludeClasses = Seq(" sglt2 "))) shouldBe empty
    current(signals, Rule.copy(minDrugs = 3)) shouldBe empty
  }

  behavior of "ClassEffects.firstFlagged"

  it should "give the first quarter two members were flagged" in {
    // a pooled table that passes in every quarter, so the members decide
    val passing = Seq(Q1, Q2, Q3).map(q => ClassQuarterCount(Sglt2, T1, q, 11L, 16L, 16L, 40L)).toDS()
    val rows = Seq(
      history(S1, T1, Q1, Unlabeled),
      history(S1, T1, Q2, Unlabeled),
      history(S2, T1, Q2, Unlabeled),
      history(S1, T1, Q3, Unlabeled),
      history(S2, T1, Q3, Unlabeled)
    )
    firstFlagged(rows, passing) shouldBe Set((Sglt2, T1, Q2))
  }

  it should "wait for the quarter in which the pooled table passes as well" in {
    val rows = for {
      q <- Seq(Q1, Q2, Q3)
      drug <- Seq(S1, S2)
    } yield history(drug, T1, q, Unlabeled)
    firstFlagged(rows) shouldBe Set((Sglt2, T1, Q3))
  }

  it should "ignore labeled rows, single drugs and other classes" in {
    val rows = Seq(
      history(S1, T1, Q3, Unlabeled),
      history(S2, T1, Q3, Labeled),
      history(O1, T1, Q3, Unlabeled),
      history(S3, T2, Q3, Unlabeled)
    )
    firstFlagged(rows) shouldBe empty
  }

  behavior of "ClassEffects.classSignal"

  it should "fail loudly when a table passes the screen with a statistic not defined" in {
    // every case of the class has the term: b = 0, so the odds ratio is not defined
    val odd = ClassQuarterCount(
      Sglt2,
      T1,
      Q3,
      classTermCases = 10L,
      classCases = 10L,
      termCases = 20L,
      allCases = 1000L
    )
    odd.table shouldBe Some(TwoByTwo(10L, 0L, 10L, 980L))
    an[IllegalStateException] should be thrownBy ClassEffects.classSignal(3, Seq(S1, S2), odd)
  }

  it should "give none for totals that contradict each other" in {
    val broken = ClassQuarterCount(
      Sglt2,
      T1,
      Q3,
      classTermCases = 10L,
      classCases = 5L,
      termCases = 20L,
      allCases = 1000L
    )
    ClassEffects.classSignal(3, Seq(S1, S2), broken) shouldBe None
    ClassEffects.pooledPasses(broken) shouldBe false
  }

  behavior of "ClassEffects.withFirstFlagged"

  it should "fill the quarter of the matching class and term only" in {
    val signals = current(
      Seq(
        signal(S1, T1, Unlabeled),
        signal(S2, T1, Unlabeled),
        signal(S1, T2, Unlabeled),
        signal(S3, T2, Unlabeled)
      )
    )
    ClassEffects
      .withFirstFlagged(signals, Seq((Sglt2, T1, Q3), (Other, T1, Q1)))
      .map(s => (s.term, s.firstFlaggedQuarter))
      .toSet shouldBe Set((T1, Some(Q3)))
  }
}
