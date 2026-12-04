package medsignal.signals.signal

import medsignal.common.SparkTestSession
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{AdverseEventStat, DrugQuarterTotal, QuarterTotal, ReactionQuarterTotal}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PairTablesSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  /** Drug 100 is on the formulary; drug 200 is not. */
  private val onFormulary = "100"
  private val other = "200"
  private val formulary = Seq(FormularyDrug(onFormulary, "drug one", "Hospital common", "test"))

  private def build(
      stat: Seq[AdverseEventStat],
      drugQ: Seq[DrugQuarterTotal],
      reacQ: Seq[ReactionQuarterTotal],
      totalQ: Seq[QuarterTotal]
  ): Seq[PairTable] =
    PairTables.build(stat.toDS(), drugQ.toDS(), reacQ.toDS(), totalQ.toDS(), formulary.toDS()).collect().toSeq

  // the worked example, spread over two quarters: 110,000 cases, 10,000 with the drug, 1,300 with the
  // reaction, 300 with both
  private val stat = Seq(
    AdverseEventStat(onFormulary, "NAUSEA", "2024Q1", 100L, 40L, 2L, 100L),
    AdverseEventStat(onFormulary, "NAUSEA", "2024Q2", 200L, 80L, 3L, 300L)
  )
  private val drugQ =
    Seq(DrugQuarterTotal(onFormulary, "2024Q1", 4000L), DrugQuarterTotal(onFormulary, "2024Q2", 6000L))
  private val reacQ =
    Seq(ReactionQuarterTotal("NAUSEA", "2024Q1", 500L), ReactionQuarterTotal("NAUSEA", "2024Q2", 800L))
  private val totalQ = Seq(QuarterTotal("2024Q1", 50000L), QuarterTotal("2024Q2", 60000L))

  behavior of "PairTables.build"

  it should "build the worked example" in {
    build(stat, drugQ, reacQ, totalQ) shouldBe
      Seq(PairTable(onFormulary, "NAUSEA", a = 300L, b = 9700L, c = 1000L, d = 99000L, seriousCases = 120L))
    PairTables.total(totalQ.toDS()) shouldBe 110000L
  }

  it should "drop non-formulary drugs" in {
    val withOther = stat :+ AdverseEventStat(other, "NAUSEA", "2024Q1", 50L, 0L, 0L, 50L)
    val drugs = drugQ :+ DrugQuarterTotal(other, "2024Q1", 900L)
    build(withOther, drugs, reacQ, totalQ).map(_.rxcui) shouldBe Seq(onFormulary)
  }

  it should "produce no row for a pair that never co-occurs" in {
    // RASH is reported, but never with the formulary drug
    val reactions = reacQ :+ ReactionQuarterTotal("RASH", "2024Q1", 700L)
    build(stat, drugQ, reactions, totalQ).map(_.term) shouldBe Seq("NAUSEA")
  }

  it should "fail the build on inconsistent marginals" in {
    // more cases with both than with the reaction at all
    val tooFew = Seq(ReactionQuarterTotal("NAUSEA", "2024Q1", 250L))
    val failure = intercept[IllegalStateException](build(stat, drugQ, tooFew, totalQ))
    failure.getMessage shouldBe "signals.signal: the counts are inconsistent for 100 and NAUSEA: " +
      "110000 cases in all, 10000 with the drug, 250 with the reaction, 300 with both"
  }

  it should "give nothing for totals that cannot form a table" in {
    PairTables.tableOf(
      100L,
      PairMarginals("1", "T", nDr = 5L, seriousCases = 1L, nD = 4L, nR = 9L)
    ) shouldBe None
    PairTables.tableOf(100L, PairMarginals("1", "T", 5L, 1L, 20L, 9L)) shouldBe
      Some(PairTable("1", "T", 5L, 15L, 4L, 76L, 1L))
  }
}
