package medsignal.advanced.interactions

import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.common.SparkTestSession
import medsignal.raw.reference.formulary.FormularyDrug
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PairCountsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import InteractionFixture._
  import spark.implicits._

  private def formulary(drugs: String*) = drugs.map(d => FormularyDrug(d, s"drug $d", "Class", "test")).toDS()

  private def drug(caseid: Long, rxcui: String) = CaseDrug(caseid, rxcui, "SS")

  private def pairsOf(drugs: Seq[CaseDrug], listed: String*): Seq[(Long, String, String)] =
    PairCounts.pairs(drugs.toDS(), formulary(listed: _*)).as[(Long, String, String)].collect().toSeq.sorted

  behavior of "PairCounts.pairs"

  it should "order pairs rxcuiA < rxcuiB and list each once per case" in {
    val drugs = Seq(drug(1L, "20"), drug(1L, "10"), drug(2L, "10"), drug(2L, "20"), drug(3L, "10"))
    pairsOf(drugs, "10", "20") shouldBe Seq((1L, "10", "20"), (2L, "10", "20"))
  }

  it should "form no pair with an off-formulary drug" in {
    val drugs = Seq(drug(1L, "10"), drug(1L, "20"), drug(1L, "99"), drug(2L, "10"), drug(2L, "99"))
    pairsOf(drugs, "10", "20") shouldBe Seq((1L, "10", "20"))
  }

  it should "yield three pairs for a case with three formulary drugs" in {
    val drugs = Seq(drug(7L, "30"), drug(7L, "10"), drug(7L, "20"))
    pairsOf(drugs, "10", "20", "30") shouldBe Seq((7L, "10", "20"), (7L, "10", "30"), (7L, "20", "30"))
  }

  it should "find the two formulary pairs of the fixture, and none with X" in {
    val pairs = PairCounts.pairs(CaseDrugs.toDS(), Formulary.toDS())
    pairs.groupBy("rxcuiA", "rxcuiB").count().as[(String, String, Long)].collect().toSet shouldBe
      Set((A, B, 30L), (B, C, 25L))
  }

  behavior of "PairCounts.pairReaction"

  it should "drop pairs under the minimum" in {
    val pairs = PairCounts.pairs(CaseDrugs.toDS(), Formulary.toDS())
    def kept(minimum: Long): Set[(String, String)] =
      PairCounts
        .pairReaction(pairs, CaseReactions.toDS(), minimum)
        .select("rxcuiA", "rxcuiB")
        .as[(String, String)]
        .collect()
        .toSet
    kept(20L) shouldBe Set((A, B), (B, C))
    kept(26L) shouldBe Set((A, B))
    kept(31L) shouldBe empty
  }

  it should "count the cases of the pair that have the reaction, each case once" in {
    val pairs = PairCounts.pairs(CaseDrugs.toDS(), Formulary.toDS())
    val rows = PairCounts
      .pairReaction(pairs, CaseReactions.toDS(), 20L)
      .as[(String, String, String, Long, Long)]
      .collect()
      .toSet
    rows shouldBe Set(
      (A, B, T, 12L, 30L),
      (A, B, Nausea, 30L, 30L),
      (B, C, T, 2L, 25L),
      (B, C, U, 10L, 25L),
      (B, C, Nausea, 25L, 25L)
    )
  }

  it should "rest on tables with one row per case and key" in {
    CaseDrugs.map(d => (d.caseid, d.rxcui)).distinct.length shouldBe CaseDrugs.length
    CaseReactions.map(r => (r.caseid, r.term)).distinct.length shouldBe CaseReactions.length
    Seq.empty[CaseReaction].toDS().count() shouldBe 0L
  }
}
