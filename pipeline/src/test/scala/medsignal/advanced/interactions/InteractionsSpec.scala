package medsignal.advanced.interactions

import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class InteractionsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import InteractionFixture._
  import spark.implicits._

  private lazy val built: Seq[InteractionSignal] =
    Interactions
      .build(
        CaseDrugs.toDS(),
        CaseReactions.toDS(),
        Formulary.toDS(),
        Stats.toDS(),
        DrugTotals.toDS(),
        ReactionTotals.toDS(),
        QuarterTotals.toDS(),
        Settings
      )
      .collect()
      .toSeq

  private def row(rxcuiA: String, rxcuiB: String, term: String): InteractionSignal =
    built
      .find(s => s.rxcuiA == rxcuiA && s.rxcuiB == rxcuiB && s.term == term)
      .getOrElse(fail(s"no row for $term"))

  private val tolerance = 1e-9

  behavior of "Interactions.build"

  it should "use a total that equals the number of cases" in {
    QuarterTotals.map(_.cases).sum shouldBe Cases.length.toLong
    QuarterTotals.map(_.cases).sum shouldBe Total
  }

  it should "keep the pairs and reactions over both minimums whose statistics are defined" in {
    // B and C with T has two cases, under the minimum of three
    built.map(s => (s.rxcuiA, s.rxcuiB, s.term)).toSet shouldBe
      Set((A, B, T), (A, B, Nausea), (B, C, U), (B, C, Nausea))
  }

  it should "give 2x2 cells that match the hand count" in {
    val s = row(A, B, T)
    (s.pairCases, s.a, s.b, s.c, s.d) shouldBe ((30L, 12L, 18L, 18L, 152L))
    s.a + s.b + s.c + s.d shouldBe Total
  }

  it should "give a pair PRR and chi-square that match the hand calculation" in {
    val s = row(A, B, T)
    // (12 / 30) / (18 / 170)
    s.pairPrr shouldBe (0.4 / (18.0 / 170.0)) +- tolerance
    // 200 * (|12 * 152 - 18 * 18| - 100)^2 / (30 * 170 * 30 * 170)
    s.chiSquare shouldBe (200.0 * 1400.0 * 1400.0 / (30.0 * 170.0 * 30.0 * 170.0)) +- tolerance
  }

  it should "compute each single-drug PRR over all cases of the drug" in {
    val s = row(A, B, T)
    // A: 14 of its 70 cases have T, against 16 of the other 130; B has the same counts
    s.prrA.getOrElse(0.0) shouldBe ((14.0 / 70.0) / (16.0 / 130.0)) +- tolerance
    s.prrB.getOrElse(0.0) shouldBe ((14.0 / 70.0) / (16.0 / 130.0)) +- tolerance
  }

  it should "divide by the higher single PRR" in {
    row(A, B, T).interactionRatio.getOrElse(0.0) shouldBe (0.4 / (18.0 / 170.0)) / 1.625 +- tolerance
    val u = row(B, C, U)
    // C alone explains U: 30 of its 65 cases against 2 of the other 135
    u.prrB.getOrElse(0.0) shouldBe ((30.0 / 65.0) / (2.0 / 135.0)) +- tolerance
    u.prrA.getOrElse(0.0) should be < 1.0
    u.interactionRatio.getOrElse(0.0) shouldBe u.pairPrr / u.prrB.getOrElse(0.0) +- tolerance
    Interactions.ratio(6.0, Some(1.5), Some(3.0)) shouldBe Some(2.0)
    Interactions.ratio(6.0, None, Some(3.0)) shouldBe Some(2.0)
  }

  it should "give no ratio when neither single PRR is defined" in {
    Interactions.ratio(6.0, None, None) shouldBe None
  }

  behavior of "Interactions.signal"

  private val counts =
    PairReactionCounts(
      A,
      B,
      T,
      pairCases = 30L,
      a = 12L,
      termCases = 30L,
      casesA = 70L,
      casesAWithTerm = 14L,
      casesB = 70L,
      casesBWithTerm = 14L,
      total = 200L
    )

  it should "build the row from the counts" in {
    Interactions.signal(counts).map(s => (s.a, s.b, s.c, s.d)) shouldBe Some((12L, 18L, 18L, 152L))
  }

  it should "give no row when the pair PRR is not defined" in {
    // every case with the reaction has both drugs, so there is nothing to compare with
    Interactions.signal(
      counts.copy(termCases = 12L, casesAWithTerm = 12L, casesBWithTerm = 12L)
    ) shouldBe None
  }

  it should "leave a single PRR empty when every case with the reaction has that drug" in {
    val s = Interactions.signal(counts.copy(casesAWithTerm = 30L))
    s.map(_.prrA) shouldBe Some(None)
    s.flatMap(_.interactionRatio) shouldBe s.map(x => x.pairPrr / x.prrB.getOrElse(0.0))
  }

  behavior of "Interactions.candidates"

  it should "drop pairs explained by one drug, and pairs under the screen" in {
    val kept = Interactions.candidates(built.toDS()).collect().map(s => (s.rxcuiA, s.rxcuiB, s.term)).toSet
    // B and C with U has a pair PRR over 2, but so has C alone; the NAUSEA rows are under the screen
    row(B, C, U).pairPrr should be >= 2.0
    kept shouldBe Set((A, B, T))
  }

  behavior of "Interactions.topPairs"

  private def made(rxcuiA: String, rxcuiB: String, term: String, a: Long, ratio: Double): InteractionSignal =
    InteractionSignal(
      rxcuiA,
      rxcuiB,
      term,
      40L,
      a,
      40L - a,
      100L,
      1000L,
      4.0,
      20.0,
      Some(4.0 / ratio),
      Some(1.0),
      Some(ratio)
    )

  it should "return one row per pair, its best term, ordered by ratio" in {
    val signals = Seq(
      made("1", "2", "RASH", 5L, 2.5),
      made("1", "2", "SYNCOPE", 6L, 3.5),
      made("1", "3", "RASH", 9L, 3.0),
      made("2", "3", "RASH", 4L, 3.5),
      // not a candidate: one drug alone passes the screen
      made("3", "4", "RASH", 9L, 9.0).copy(prrB = Some(2.5))
    ).toDS()

    Interactions
      .topPairs(signals, 10)
      .map(t => (t.rxcuiA, t.rxcuiB, t.bestTerm, t.interactionRatio, t.a)) shouldBe Seq(
      ("1", "2", "SYNCOPE", 3.5, 6L),
      ("2", "3", "RASH", 3.5, 4L),
      ("1", "3", "RASH", 3.0, 9L)
    )
    Interactions.topPairs(signals, 1).map(_.bestTerm) shouldBe Seq("SYNCOPE")
  }
}
