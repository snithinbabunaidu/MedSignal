package medsignal.advanced.classeffect

import medsignal.common.SparkTestSession
import medsignal.stats.TwoByTwo
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ClassCountsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import ClassEffectFixture._
  import spark.implicits._

  private lazy val counts: Seq[ClassQuarterCount] = ClassCounts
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

  private def of(drugClass: String, term: String): Seq[ClassQuarterCount] =
    counts.filter(c => c.drugClass == drugClass && c.term == term).sortBy(_.quarter)

  behavior of "ClassCounts.running"

  it should "add up the quarters in order" in {
    ClassCounts.running(Seq(Q1, Q2, Q3), Seq(Q3 -> 5L, Q1 -> 6L, Q2 -> 1L)) shouldBe
      Seq(Q1 -> 6L, Q2 -> 7L, Q3 -> 12L)
  }

  it should "keep the running total in a quarter with no new cases" in {
    ClassCounts.running(Seq(Q1, Q2, Q3), Seq(Q1 -> 6L, Q3 -> 5L)) shouldBe Seq(Q1 -> 6L, Q2 -> 6L, Q3 -> 11L)
  }

  it should "give no entry before the first case and count cases from before the grid" in {
    ClassCounts.running(Seq(Q1, Q2, Q3), Seq(Q2 -> 4L)) shouldBe Seq(Q2 -> 4L, Q3 -> 4L)
    ClassCounts.running(Seq(Q2, Q3), Seq("2019Q4" -> 2L, Q1 -> 1L, Q3 -> 1L)) shouldBe Seq(Q2 -> 3L, Q3 -> 4L)
    ClassCounts.running(Seq(Q1, Q2), Seq.empty) shouldBe empty
  }

  behavior of "ClassCounts.grid"

  it should "fill gaps and start at the given quarter" in {
    ClassCounts
      .grid(Seq("2019Q3", "2020Q2", "2019Q4"), None) shouldBe Seq("2019Q3", "2019Q4", "2020Q1", "2020Q2")
    ClassCounts.grid(Seq("2019Q3", "2020Q2"), Some("2020Q1")) shouldBe Seq("2020Q1", "2020Q2")
    ClassCounts.grid(Seq.empty, None) shouldBe empty
  }

  behavior of "ClassCounts.byQuarter"

  it should "count a case with two drugs of the class once" in {
    // case 4 lists S1 and S2 with T1: the member drugs have 4 and 3 such cases in 2020Q1, the class has 6
    of(Sglt2, T1).headOption.map(c => (c.quarter, c.classTermCases, c.classCases)) shouldBe Some((Q1, 6L, 9L))
  }

  it should "give cumulative counts that include earlier quarters" in {
    of(Sglt2, T1).lastOption shouldBe Some(ClassQuarterCount(Sglt2, T1, Q3, 11L, 16L, 16L, 40L))
    of(Sglt2, T2).map(c => (c.quarter, c.classTermCases, c.termCases)) shouldBe
      Seq((Q1, 3L, 5L), (Q2, 5L, 10L), (Q3, 6L, 16L))
  }

  it should "keep the running total in a quarter with no new cases" in {
    of(Sglt2, T1).map(c => (c.quarter, c.classTermCases)) shouldBe Seq((Q1, 6L), (Q2, 6L), (Q3, 11L))
    // the class and the background still grow in that quarter
    of(Sglt2, T1).find(_.quarter == Q2) shouldBe Some(ClassQuarterCount(Sglt2, T1, Q2, 6L, 11L, 10L, 25L))
  }

  it should "give d as all cases minus class minus term plus both" in {
    of(Sglt2, T1).flatMap(_.table) shouldBe Seq(
      TwoByTwo(6L, 3L, 3L, 3L),
      TwoByTwo(6L, 5L, 4L, 10L),
      TwoByTwo(11L, 5L, 5L, 19L)
    )
  }

  it should "build only the pairs that occur, from their first quarter" in {
    counts.map(c => (c.drugClass, c.term)).toSet shouldBe Set(
      (Sglt2, T1),
      (Sglt2, T2),
      (Other, T1),
      (Other, T2)
    )
    of(Other, T2) shouldBe Seq(ClassQuarterCount(Other, T2, Q3, 2L, 5L, 16L, 40L))
    of(Other, T1).map(c => (c.quarter, c.classTermCases, c.classCases)) shouldBe
      Seq((Q1, 2L, 2L), (Q2, 3L, 3L), (Q3, 3L, 5L))
    counts.length shouldBe 10
  }

  it should "leave out quarters before the first one asked for and still count their cases" in {
    val late = ClassCounts
      .byQuarter(
        Cases.toDS(),
        CaseDrugs.toDS(),
        CaseReactions.toDS(),
        Formulary.toDS(),
        ReactionTotals.toDS(),
        QuarterTotals.toDS(),
        Some(Q2)
      )
      .collect()
      .toSeq
    late.map(_.quarter).toSet shouldBe Set(Q2, Q3)
    late.toSet shouldBe counts.filter(_.quarter >= Q2).toSet
  }

  it should "agree with the background totals of the fixture" in {
    QuarterTotals.map(_.cases).sum shouldBe Total
    ReactionTotals.filter(_.term == T1).map(t => (t.quarter, t.cases)) shouldBe Seq(
      (Q1, 9L),
      (Q2, 1L),
      (Q3, 6L)
    )
  }
}
