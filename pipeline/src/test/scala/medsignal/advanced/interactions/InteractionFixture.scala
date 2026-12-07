package medsignal.advanced.interactions

import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.clean.cases.Case
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{AdverseEventStat, DrugQuarterTotal, QuarterTotal, ReactionQuarterTotal}

/** 200 cases laid out by hand.
  *
  * Drugs A, B and C are on the formulary; X is not.
  *   - A is in cases 1 to 70, B in 1 to 30 and 71 to 110, so A and B are together in cases 1 to 30.
  *   - C is in cases 71 to 95 (with B: 25 cases) and 111 to 150.
  *   - X is in cases 1 to 5 (with A and B) and 151 to 170.
  *
  * Reactions:
  *   - T is in 30 cases: 1 to 12 (with A and B), 31 and 32 (A alone), 71 and 72 (B, and C), 111 to 124.
  *   - U goes with C: cases 71 to 80, 111 to 130, and two cases with no listed drug, 181 and 182.
  *   - NAUSEA is in cases 1 to 180.
  *
  * So for A and B with T: a = 12, b = 18, c = 18, d = 152.
  */
object InteractionFixture {

  val A: String = "100"
  val B: String = "200"
  val C: String = "300"
  val X: String = "900"

  val T: String = "TORSADE DE POINTES"
  val U: String = "URTICARIA"
  val Nausea: String = "NAUSEA"

  val Total: Long = 200L

  private val drugCases: Map[String, Set[Long]] = Map(
    A -> (1L to 70L).toSet,
    B -> ((1L to 30L) ++ (71L to 110L)).toSet,
    C -> ((71L to 95L) ++ (111L to 150L)).toSet,
    X -> ((1L to 5L) ++ (151L to 170L)).toSet
  )

  private val termCases: Map[String, Set[Long]] = Map(
    T -> ((1L to 12L) ++ Seq(31L, 32L, 71L, 72L) ++ (111L to 124L)).toSet,
    U -> ((71L to 80L) ++ (111L to 130L) ++ Seq(181L, 182L)).toSet,
    Nausea -> (1L to 180L).toSet
  )

  /** The first hundred cases were received in one quarter, the rest in the next. */
  private def quarter(caseid: Long): String = if (caseid <= 100L) "2025Q1" else "2025Q2"

  val Formulary: Seq[FormularyDrug] = Seq(
    FormularyDrug(A, "drug a", "Class", "test"),
    FormularyDrug(B, "drug b", "Class", "test"),
    FormularyDrug(C, "drug c", "Class", "test")
  )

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

  /** The count tables as G1 writes them: formulary drugs only in the stats, every drug in the drug totals. */
  val Stats: Seq[AdverseEventStat] = for {
    drug <- Formulary.map(_.rxcui)
    (term, cases) <- termCases.toSeq.sortBy(_._1)
    (q, n) <- byQuarter(cases.intersect(drugCases(drug)))
  } yield AdverseEventStat(drug, term, q, n, 0L, 0L, n)

  val DrugTotals: Seq[DrugQuarterTotal] = for {
    (rxcui, cases) <- drugCases.toSeq.sortBy(_._1)
    (q, n) <- byQuarter(cases)
  } yield DrugQuarterTotal(rxcui, q, n)

  val ReactionTotals: Seq[ReactionQuarterTotal] = for {
    (term, cases) <- termCases.toSeq.sortBy(_._1)
    (q, n) <- byQuarter(cases)
  } yield ReactionQuarterTotal(term, q, n)

  val QuarterTotals: Seq[QuarterTotal] = byQuarter((1L to Total).toSet).map { case (q, n) =>
    QuarterTotal(q, n)
  }

  val Settings: InteractionSettings =
    InteractionSettings(minPairCases = 20L, minPairReactionCases = 3L, compareWithMotif = true)
}
