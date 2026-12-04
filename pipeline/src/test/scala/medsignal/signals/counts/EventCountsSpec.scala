package medsignal.signals.counts

import medsignal.clean.casedetail.{CaseDrug, CaseOutcome, CaseReaction}
import medsignal.clean.cases.Case
import medsignal.common.SparkTestSession
import medsignal.raw.reference.formulary.FormularyDrug
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class EventCountsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  /** Drug A is on the formulary; drug B is not. */
  private val drugA = "100"
  private val drugB = "200"
  private val formulary = Seq(FormularyDrug(drugA, "drug a", "Hospital common", "test"))

  private def aCase(caseid: Long, quarter: String): Case =
    Case(caseid, caseid * 10 + 1, 1, quarter, None, dateIsPartial = false, None, None, None, None)

  private def stats(
      cases: Seq[Case],
      drugs: Seq[CaseDrug],
      reactions: Seq[CaseReaction],
      outcomes: Seq[CaseOutcome] = Nil
  ): Seq[AdverseEventStat] =
    EventCounts
      .eventStats(cases.toDS(), drugs.toDS(), reactions.toDS(), outcomes.toDS(), formulary.toDS())
      .collect()
      .toSeq
      .sortBy(s => (s.rxcui, s.term, s.quarter))

  behavior of "EventCounts.eventStats"

  it should "count distinct cases" in {
    val cases = Seq(aCase(1, "2024Q1"), aCase(2, "2024Q1"), aCase(3, "2024Q1"))
    val drugs = Seq(CaseDrug(1, drugA, "PS"), CaseDrug(2, drugA, "SS"), CaseDrug(3, drugA, "PS"))
    val reactions = Seq(CaseReaction(1, "NAUSEA"), CaseReaction(2, "NAUSEA"), CaseReaction(3, "NAUSEA"))
    stats(cases, drugs, reactions) shouldBe Seq(AdverseEventStat(drugA, "NAUSEA", "2024Q1", 3L, 0L, 0L, 3L))
  }

  it should "count a case with two reactions once in each" in {
    val cases = Seq(aCase(1, "2024Q1"))
    val drugs = Seq(CaseDrug(1, drugA, "PS"))
    val reactions = Seq(CaseReaction(1, "NAUSEA"), CaseReaction(1, "RASH"))
    stats(cases, drugs, reactions) shouldBe Seq(
      AdverseEventStat(drugA, "NAUSEA", "2024Q1", 1L, 0L, 0L, 1L),
      AdverseEventStat(drugA, "RASH", "2024Q1", 1L, 0L, 0L, 1L)
    )
    EventCounts.drugTotals(cases.toDS(), drugs.toDS()).collect() shouldBe
      Array(DrugQuarterTotal(drugA, "2024Q1", 1L))
  }

  it should "count serious and death cases" in {
    val cases = Seq(aCase(1, "2024Q1"), aCase(2, "2024Q1"), aCase(3, "2024Q1"))
    val drugs = cases.map(c => CaseDrug(c.caseid, drugA, "PS"))
    val reactions = cases.map(c => CaseReaction(c.caseid, "NAUSEA"))
    val outcomes = Seq(CaseOutcome(1, "HO"), CaseOutcome(2, "DE"), CaseOutcome(2, "HO"))
    stats(cases, drugs, reactions, outcomes) shouldBe
      Seq(AdverseEventStat(drugA, "NAUSEA", "2024Q1", 3L, 2L, 1L, 3L))
    // a case with no outcome is not serious: it has no row at all
    EventCounts.caseFlags(outcomes.toDS()).as[(Long, Int, Int)].collect().toSet shouldBe
      Set((1L, 1, 0), (2L, 1, 1))
  }

  it should "run cumulative totals over quarters" in {
    val cases = Seq(
      aCase(1, "2024Q1"),
      aCase(2, "2024Q1"),
      aCase(3, "2024Q3"),
      aCase(4, "2024Q3"),
      aCase(5, "2024Q3")
    )
    val drugs = cases.map(c => CaseDrug(c.caseid, drugA, "PS"))
    val reactions = cases.map(c => CaseReaction(c.caseid, "NAUSEA")) :+ CaseReaction(5, "RASH")
    // no row for 2024Q2, which has no case
    stats(cases, drugs, reactions) shouldBe Seq(
      AdverseEventStat(drugA, "NAUSEA", "2024Q1", 2L, 0L, 0L, 2L),
      AdverseEventStat(drugA, "NAUSEA", "2024Q3", 3L, 0L, 0L, 5L),
      AdverseEventStat(drugA, "RASH", "2024Q3", 1L, 0L, 0L, 1L)
    )
  }

  it should "leave non-formulary drugs out of AdverseEventStat but keep them in DrugQuarterTotal" in {
    val cases = Seq(aCase(1, "2024Q1"), aCase(2, "2024Q1"))
    val drugs = Seq(CaseDrug(1, drugA, "PS"), CaseDrug(1, drugB, "SS"), CaseDrug(2, drugB, "PS"))
    val reactions = Seq(CaseReaction(1, "NAUSEA"), CaseReaction(2, "NAUSEA"))
    stats(cases, drugs, reactions) shouldBe Seq(AdverseEventStat(drugA, "NAUSEA", "2024Q1", 1L, 0L, 0L, 1L))
    EventCounts.drugTotals(cases.toDS(), drugs.toDS()).collect().toSet shouldBe
      Set(DrugQuarterTotal(drugA, "2024Q1", 1L), DrugQuarterTotal(drugB, "2024Q1", 2L))
  }

  behavior of "the background totals"

  it should "use all cases for reaction and quarter totals" in {
    // case 2 has only a non-formulary drug, case 3 has no resolved drug at all
    val cases = Seq(aCase(1, "2024Q1"), aCase(2, "2024Q1"), aCase(3, "2024Q2"))
    val reactions = Seq(CaseReaction(1, "NAUSEA"), CaseReaction(2, "NAUSEA"), CaseReaction(3, "NAUSEA"))
    EventCounts.reactionTotals(cases.toDS(), reactions.toDS()).collect().toSet shouldBe
      Set(ReactionQuarterTotal("NAUSEA", "2024Q1", 2L), ReactionQuarterTotal("NAUSEA", "2024Q2", 1L))
    EventCounts.quarterTotals(cases.toDS()).collect().toSet shouldBe
      Set(QuarterTotal("2024Q1", 2L), QuarterTotal("2024Q2", 1L))
  }

  private val manyCases =
    (1L to 12L).map(i => aCase(i, if (i <= 5) "2024Q1" else if (i <= 9) "2024Q2" else "2024Q4"))
  private val manyDrugs =
    manyCases.map(c => CaseDrug(c.caseid, drugA, "PS")) ++ manyCases
      .filter(_.caseid % 2 == 0)
      .map(c => CaseDrug(c.caseid, drugB, "SS"))
  private val manyReactions =
    manyCases.map(c => CaseReaction(c.caseid, "NAUSEA")) ++ manyCases
      .filter(_.caseid % 3 == 0)
      .map(c => CaseReaction(c.caseid, "RASH"))
  private val manyOutcomes =
    Seq(CaseOutcome(1, "DE"), CaseOutcome(1, "HO"), CaseOutcome(6, "HO"), CaseOutcome(12, "OT"))

  it should "have unique primary keys in all four tables" in {
    val cases = manyCases.toDS()
    val eventStats =
      EventCounts
        .eventStats(cases, manyDrugs.toDS(), manyReactions.toDS(), manyOutcomes.toDS(), formulary.toDS())
        .collect()
    val drugTotals = EventCounts.drugTotals(cases, manyDrugs.toDS()).collect()
    val reactionTotals = EventCounts.reactionTotals(cases, manyReactions.toDS()).collect()
    val quarterTotals = EventCounts.quarterTotals(cases).collect()
    eventStats.map(s => (s.rxcui, s.term, s.quarter)).distinct should have length eventStats.length.toLong
    drugTotals.map(t => (t.rxcui, t.quarter)).distinct should have length drugTotals.length.toLong
    reactionTotals.map(t => (t.term, t.quarter)).distinct should have length reactionTotals.length.toLong
    quarterTotals.map(_.quarter).distinct should have length quarterTotals.length.toLong
    // the inputs this relies on: one row per case and drug, one row per case and term
    manyDrugs.map(d => (d.caseid, d.rxcui)).distinct should have length manyDrugs.length.toLong
    manyReactions.map(r => (r.caseid, r.term)).distinct should have length manyReactions.length.toLong
    eventStats.map(_.cases).sum shouldBe 16L // 12 NAUSEA and 4 RASH, each case once per term
    quarterTotals.map(_.cases).sum shouldBe 12L
  }

  behavior of "EventCounts.reconcile"

  private def reconcile(drugs: Seq[CaseDrug], reactions: Seq[CaseReaction]): Reconciliation = {
    val cases = manyCases.toDS()
    EventCounts.reconcile(
      cases,
      drugs.toDS(),
      reactions.toDS(),
      EventCounts.eventStats(cases, drugs.toDS(), reactions.toDS(), manyOutcomes.toDS(), formulary.toDS()),
      EventCounts.drugTotals(cases, drugs.toDS()),
      EventCounts.reactionTotals(cases, reactions.toDS()),
      EventCounts.quarterTotals(cases)
    )
  }

  it should "find nothing wrong with counts built from consistent tables" in {
    val check = reconcile(manyDrugs, manyReactions)
    check shouldBe Reconciliation(12L, 12L, 16L, 16L, 0L, 0L)
    check.problems shouldBe empty
  }

  it should "report a drug counted twice in a case" in {
    val check = reconcile(manyDrugs :+ CaseDrug(1, drugA, "SS"), manyReactions)
    check.drugsOutOfStep shouldBe 1L
    check.problems shouldBe
      List("1 drugs whose DrugQuarterTotal sum differs from their distinct cases in case_drug")
  }

  it should "report reactions of cases that are not in clean.case, and name every problem" in {
    val check = reconcile(manyDrugs, manyReactions :+ CaseReaction(999, "NAUSEA"))
    check.reactionRows shouldBe 16L
    check.problems shouldBe empty // the stray row is dropped by both sides, so the totals still agree
    Reconciliation(10L, 9L, 5L, 4L, 2L, 3L).problems shouldBe List(
      "QuarterTotal sums to 9 cases but clean.case has 10",
      "ReactionQuarterTotal sums to 4 but case_reaction has 5 rows of cases in clean.case",
      "2 drugs whose DrugQuarterTotal sum differs from their distinct cases in case_drug",
      "3 AdverseEventStat rows break cases <= drug total, serious <= cases or death <= serious"
    )
  }
}
