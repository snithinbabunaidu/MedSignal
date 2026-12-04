package medsignal.signals.shrinkage

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RankingComparisonSpec extends AnyFlatSpec with should.Matchers {

  /** A list of pairs of one drug, ranked in the order given; each term has ten cases unless said. */
  private def list(terms: String*): Seq[Ranked] =
    terms.zipWithIndex.map { case (term, i) => Ranked("1", term, 10L, 100.0 - i, i + 1) }

  private def withCases(cases: Long*): Seq[Ranked] =
    cases.zipWithIndex.map { case (a, i) => Ranked("1", s"T$i", a, 100.0 - i, i + 1) }

  behavior of "RankingComparison"

  it should "count common pairs as the overlap" in {
    RankingComparison.overlap(list("A", "B", "C", "D", "E"), list("C", "X", "A", "Y", "E")) shouldBe 3
    RankingComparison.overlap(list("A"), Seq.empty) shouldBe 0
  }

  it should "tell pairs of different drugs apart" in {
    val other = list("A", "B").map(_.copy(rxcui = "2"))
    RankingComparison.overlap(list("A", "B"), other) shouldBe 0
  }

  it should "give a jaccard of 1 for identical lists and 0 for disjoint lists" in {
    RankingComparison.jaccard(list("A", "B", "C"), list("C", "B", "A")) shouldBe 1.0
    RankingComparison.jaccard(list("A", "B"), list("X", "Y")) shouldBe 0.0
    RankingComparison.jaccard(list("A", "B", "C"), list("B", "C", "D")) shouldBe 0.5
    RankingComparison.jaccard(Seq.empty, Seq.empty) shouldBe 0.0
  }

  it should "give a spearman of 1 for the same order and -1 for the reversed order" in {
    val order = list("A", "B", "C", "D", "E")
    RankingComparison.spearman(order, list("A", "B", "C", "D", "E")) shouldBe Some(1.0)
    RankingComparison.spearman(order, list("E", "D", "C", "B", "A")) shouldBe Some(-1.0)
  }

  it should "rank the common pairs again before comparing them" in {
    // the common pairs A, B, C are in the same order in both lists, whatever lies between them
    RankingComparison.spearman(
      list("A", "X", "B", "Y", "C"),
      list("Z", "A", "B", "W", "V", "C")
    ) shouldBe Some(1.0)
    // one swap among four common pairs: 1 - 6 * 2 / (4 * 15)
    RankingComparison.spearman(list("A", "B", "C", "D"), list("B", "A", "C", "D")) shouldBe Some(0.8)
  }

  it should "leave spearman undefined below three common pairs" in {
    RankingComparison.spearman(list("A", "B", "C"), list("A", "B", "X")) shouldBe None
    RankingComparison.spearman(list("A", "B"), list("A", "B")) shouldBe None
  }

  it should "give the median of the cases" in {
    RankingComparison.medianCases(withCases(3L, 5L, 100L)) shouldBe 5.0
    RankingComparison.medianCases(withCases(100L, 3L, 5L, 7L)) shouldBe 6.0
    RankingComparison.medianCases(Seq.empty) shouldBe 0.0
  }

  it should "give the share of small counts" in {
    RankingComparison.smallCountShare(withCases(3L, 4L, 10L, 20L)) shouldBe 0.5
    RankingComparison.smallCountShare(withCases(3L, 4L, 10L, 20L), below = 4L) shouldBe 0.25
    RankingComparison.smallCountShare(Seq.empty) shouldBe 0.0
  }

  it should "count only the pairs that are known warnings" in {
    val warnings = Set(("1", "B"), ("1", "D"), ("2", "A"), ("1", "ZZZ"))
    RankingComparison.warningsHit(list("A", "B", "C", "D"), warnings) shouldBe 2
    RankingComparison.warningsHit(list("A", "B"), Set.empty) shouldBe 0
  }

  it should "list the pairs of one list that the other lacks, in order" in {
    RankingComparison.onlyIn(list("A", "B", "C", "D"), list("D", "B")).map(_.term) shouldBe Seq("A", "C")
  }
}
