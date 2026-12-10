package medsignal.advanced.classeffect

import java.sql.Date

import medsignal.backtest.asof.SignalHistory
import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.clean.cases.Case
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.warnings.FdaWarning
import medsignal.signals.counts.{QuarterTotal, ReactionQuarterTotal}
import medsignal.signals.signal.Signal

/** 40 cases laid out by hand, in three quarters: cases 1 to 15 in 2020Q1, 16 to 25 in 2020Q2, 26 to 40 in
  * 2020Q3.
  *
  * Class SGLT2 has the drugs S1, S2 and S3; class OTHER has O1; X is not on the formulary.
  *   - S1 is in cases 1, 2, 3, 4, 7, 8 and 30; S2 in 4, 5, 6, 26, 27 and 28; S3 in 9, 16, 17 and 29. Case 4
  *     lists both S1 and S2.
  *   - O1 is in cases 10, 11, 18, 31 and 32. Every other case has X.
  *
  * Reactions:
  *   - T1 is in cases 1 to 6, 10, 11, 14, 18, 26 to 30 and 33.
  *   - T2 is in cases 7, 8, 9, 12, 13, 16, 17, 19, 20, 21, 30, 31, 32, 34, 35 and 36. Case 30 has both terms.
  *   - T3 is in cases 15, 22 to 25 and 37 to 40.
  *
  * So for SGLT2 and T1, counted up to each quarter (class and term, class, term, all):
  *   - 2020Q1: 6, 9, 9, 15
  *   - 2020Q2: 6, 11, 10, 25 (no new case of the class with the term)
  *   - 2020Q3: 11, 16, 16, 40, the table a = 11, b = 5, c = 5, d = 19
  *
  * The pooled table passes the screen in 2020Q3 only: its PRR is 1.33 in 2020Q1, 1.91 in 2020Q2 and 3.30 in
  * 2020Q3.
  */
object ClassEffectFixture {

  val S1: String = "101"
  val S2: String = "102"
  val S3: String = "103"
  val O1: String = "201"
  val X: String = "900"

  val Sglt2: String = "SGLT2"
  val Other: String = "OTHER"

  val T1: String = "KETOACIDOSIS"
  val T2: String = "NAUSEA"
  val T3: String = "HEADACHE"

  val Q1: String = "2020Q1"
  val Q2: String = "2020Q2"
  val Q3: String = "2020Q3"

  val Total: Long = 40L

  val Formulary: Seq[FormularyDrug] = Seq(
    FormularyDrug(S1, "drug s1", Sglt2, "test"),
    FormularyDrug(S2, "drug s2", Sglt2, "test"),
    FormularyDrug(S3, "drug s3", Sglt2, "test"),
    FormularyDrug(O1, "drug o1", Other, "test")
  )

  private val formularyCases: Map[String, Set[Long]] = Map(
    S1 -> Set(1L, 2L, 3L, 4L, 7L, 8L, 30L),
    S2 -> Set(4L, 5L, 6L, 26L, 27L, 28L),
    S3 -> Set(9L, 16L, 17L, 29L),
    O1 -> Set(10L, 11L, 18L, 31L, 32L)
  )

  private val drugCases: Map[String, Set[Long]] =
    formularyCases + (X -> (1L to Total).toSet.diff(formularyCases.values.flatten.toSet))

  private val termCases: Map[String, Set[Long]] = Map(
    T1 -> ((1L to 6L) ++ Seq(10L, 11L, 14L, 18L) ++ (26L to 30L) ++ Seq(33L)).toSet,
    T2 -> Set(7L, 8L, 9L, 12L, 13L, 16L, 17L, 19L, 20L, 21L, 30L, 31L, 32L, 34L, 35L, 36L),
    T3 -> (Seq(15L) ++ (22L to 25L) ++ (37L to 40L)).toSet
  )

  def quarter(caseid: Long): String = if (caseid <= 15L) Q1 else if (caseid <= 25L) Q2 else Q3

  val Cases: Seq[Case] =
    (1L to Total).map(id =>
      Case(id, id * 10L, 1, quarter(id), None, dateIsPartial = false, None, None, None, None)
    )

  val CaseDrugs: Seq[CaseDrug] = for {
    (rxcui, cases) <- drugCases.toSeq.sortBy(_._1)
    caseid <- cases.toSeq.sorted
  } yield CaseDrug(caseid, rxcui, "PS")

  val CaseReactions: Seq[CaseReaction] = for {
    (term, cases) <- termCases.toSeq.sortBy(_._1)
    caseid <- cases.toSeq.sorted
  } yield CaseReaction(caseid, term)

  private def byQuarter(cases: Set[Long]): Seq[(String, Long)] =
    cases.toSeq.groupBy(quarter).map { case (q, ids) => q -> ids.size.toLong }.toSeq.sortBy(_._1)

  /** The background totals as G1 writes them: a row only for a quarter with a case. */
  val ReactionTotals: Seq[ReactionQuarterTotal] = for {
    (term, cases) <- termCases.toSeq.sortBy(_._1)
    (q, n) <- byQuarter(cases)
  } yield ReactionQuarterTotal(term, q, n)

  val QuarterTotals: Seq[QuarterTotal] =
    byQuarter((1L to Total).toSet).map { case (q, n) => QuarterTotal(q, n) }

  val Unlabeled: String = "unlabeled"
  val Labeled: String = "labeled"
  val NoLabel: String = "no_label"

  val Rule: ClassEffectSettings =
    ClassEffectSettings(minDrugs = 2, countNoLabel = false, excludeClasses = Seq.empty)

  /** A signal row. With ten cases its own table passes the screen; with two it does not. */
  def signal(rxcui: String, term: String, status: String, a: Long = 10L): Signal =
    Signal(
      rxcui,
      term,
      a,
      b = 90L,
      c = 100L,
      d = 9800L,
      prr = 9.9,
      chiSquare = 70.0,
      ror = 10.9,
      rorLower = 5.5,
      rorUpper = 21.0,
      seriousShare = 0.5,
      growth4q = 0.0,
      score = 1.0,
      firstFlaggedQuarter = None,
      indicationFlag = false,
      spikeFlag = false,
      labeledStatus = status,
      decidingSetId = None,
      decidingVersion = None,
      passage = None,
      sectionsSearched = Seq.empty,
      triageStatus = Signal.Open
    )

  def history(rxcui: String, term: String, asOf: String, status: String, a: Long = 10L): SignalHistory =
    SignalHistory.fromSignal(signal(rxcui, term, status, a), asOf)

  def warning(id: String, scope: String, target: String, terms: Seq[String], date: String): FdaWarning =
    FdaWarning(id, scope, target, terms, Date.valueOf(date), s"https://example.org/$id")
}
