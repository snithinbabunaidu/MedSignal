package medsignal.clean.casedetail

import medsignal.clean.cases.Case
import medsignal.common.{Reject, SparkTestSession}
import medsignal.identity.DrugXref
import medsignal.raw.faers.{FaersDrug, FaersIndi, FaersOutc, FaersReac}
import org.apache.spark.sql.Dataset
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class CaseDetailTransformsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val aspirin = "1191"
  private val metformin = "6809"
  private val canagliflozin = "1373458"

  private val quarter = "2024Q1"

  /** The version of a case that `clean.case` kept. */
  private def kept(caseid: Long, primaryid: Long): Case =
    Case(caseid, primaryid, 1, quarter, None, dateIsPartial = false, None, None, None, None)

  private def drug(
      primaryid: Long,
      caseid: Long,
      seq: Int,
      role: String,
      name: String,
      prodAi: Option[String] = None
  ) =
    FaersDrug(primaryid, caseid, seq, role, name, prodAi, quarter)

  private val xref: Dataset[DrugXref] = Seq(
    DrugXref("ASPIRIN", Some(aspirin), "exact", 0.90),
    DrugXref("BAYER ASPIRIN 81MG", Some(aspirin), "stripped", 0.70),
    DrugXref("METFORMIN", Some(metformin), "exact", 0.90),
    DrugXref("INVOKAMET", Some(canagliflozin), "prod_ai", 0.95),
    DrugXref("INVOKAMET", Some(metformin), "prod_ai", 0.95),
    DrugXref("XYZZY", None, "none", 0.0)
  ).toDS()

  private def caseDrug(drugs: Seq[FaersDrug], cases: Seq[Case]): Set[CaseDrug] =
    CaseDetailTransforms.caseDrug(drugs.toDS(), cases.toDS(), xref).collect().toSet

  behavior of "CaseDetailTransforms.caseDrug"

  it should "ignore superseded versions" in {
    // case 100 has versions 1 and 2 with different drugs; clean.case kept version 2
    val drugs = Seq(drug(1001, 100, 1, "PS", "ASPIRIN"), drug(1002, 100, 1, "PS", "METFORMIN"))
    caseDrug(drugs, Seq(kept(100, 1002))) shouldBe Set(CaseDrug(100L, metformin, "PS"))
  }

  it should "count a drug listed twice in one case once" in {
    val drugs = Seq(drug(2001, 200, 1, "SS", "Aspirin"), drug(2001, 200, 2, "SS", "bayer  aspirin 81mg"))
    caseDrug(drugs, Seq(kept(200, 2001))) shouldBe Set(CaseDrug(200L, aspirin, "SS"))
  }

  it should "let primary suspect win" in {
    val drugs = Seq(drug(2001, 200, 1, "SS", "ASPIRIN"), drug(2001, 200, 2, " ps ", "BAYER ASPIRIN 81MG"))
    caseDrug(drugs, Seq(kept(200, 2001))) shouldBe Set(CaseDrug(200L, aspirin, "PS"))
  }

  it should "exclude concomitant and interacting drugs" in {
    val drugs = Seq(
      drug(2001, 200, 1, "C", "ASPIRIN"),
      drug(2001, 200, 2, "I", "METFORMIN"),
      drug(2001, 200, 3, "SS", "METFORMIN")
    )
    caseDrug(drugs, Seq(kept(200, 2001))) shouldBe Set(CaseDrug(200L, metformin, "SS"))
    caseDrug(drugs.take(2), Seq(kept(200, 2001))) shouldBe empty
  }

  it should "give one row per ingredient for a combination product" in {
    val drugs = Seq(drug(2001, 200, 1, "PS", "INVOKAMET"), drug(2001, 200, 2, "SS", "METFORMIN"))
    caseDrug(drugs, Seq(kept(200, 2001))) shouldBe
      Set(CaseDrug(200L, canagliflozin, "PS"), CaseDrug(200L, metformin, "PS"))
  }

  it should "give no row and no reject for an unresolved drug, and count it" in {
    val drugs = Seq(
      drug(2001, 200, 1, "PS", "XYZZY"), // in drug_xref with method none
      drug(2001, 200, 2, "SS", "NEVER SEEN"), // not in drug_xref at all
      drug(2001, 200, 3, "C", "XYZZY"), // unresolved, but not a suspect
      drug(2001, 200, 4, "SS", "ASPIRIN"),
      drug(9999, 900, 1, "PS", "XYZZY") // not a current version
    )
    val cases = Seq(kept(200, 2001))
    caseDrug(drugs, cases) shouldBe Set(CaseDrug(200L, aspirin, "SS"))
    CaseDetailTransforms.drugRowCounts(drugs.toDS(), cases.toDS(), xref) shouldBe DrugRowCounts(4L, 2L)
  }

  it should "use the active-ingredient text as the key when the name is empty" in {
    val drugs = Seq(drug(2001, 200, 1, "PS", " ", Some("metformin")))
    caseDrug(drugs, Seq(kept(200, 2001))) shouldBe Set(CaseDrug(200L, metformin, "PS"))
  }

  behavior of "CaseDetailTransforms.caseReaction"

  it should "upper-case, trim and de-duplicate reaction terms, and reject an empty one" in {
    val reactions = Seq(
      FaersReac(2001, 200, " nausea", quarter),
      FaersReac(2001, 200, "NAUSEA", quarter),
      FaersReac(2001, 200, "Headache", quarter),
      FaersReac(2001, 200, "  ", quarter),
      FaersReac(1001, 100, "Rash", quarter) // superseded version
    ).toDS()
    val cases = Seq(kept(200, 2001), kept(100, 1002)).toDS()
    val (rows, rejects) = CaseDetailTransforms.caseReaction(reactions, cases, "run-1")
    rows.collect().toSet shouldBe Set(CaseReaction(200L, "NAUSEA"), CaseReaction(200L, "HEADACHE"))
    rejects.collect() shouldBe Array(
      Reject("faers", "raw.faers_reac", 0L, "2001:  ", "empty reaction term", "run-1")
    )
    CaseDetailTransforms.reactionRowCounts(reactions, cases) shouldBe RowCounts(4L, 1L)
  }

  behavior of "CaseDetailTransforms.caseOutcome"

  it should "reject an unknown outcome code and keep the seven known ones" in {
    val outcomes = Seq(
      FaersOutc(2001, 200, "XX", quarter),
      FaersOutc(2001, 200, " de ", quarter),
      FaersOutc(2001, 200, "DE", quarter),
      FaersOutc(2001, 200, "HO", quarter),
      FaersOutc(1001, 100, "LT", quarter) // superseded version
    ).toDS()
    val cases = Seq(kept(200, 2001)).toDS()
    val (rows, rejects) = CaseDetailTransforms.caseOutcome(outcomes, cases, "run-1")
    rows.collect().toSet shouldBe Set(CaseOutcome(200L, "DE"), CaseOutcome(200L, "HO"))
    rejects.collect() shouldBe Array(
      Reject("faers", "raw.faers_outc", 0L, "2001:XX", "unknown outcome code", "run-1")
    )
    CaseDetailTransforms.outcomeRowCounts(outcomes, cases) shouldBe RowCounts(4L, 1L)
    CaseDetailTransforms.OutcomeCodes shouldBe Seq("DE", "LT", "HO", "DS", "CA", "RI", "OT")
  }

  behavior of "CaseDetailTransforms.caseIndication"

  it should "attach an indication to the drug with the matching sequence number" in {
    val drugs = Seq(
      drug(2001, 200, 1, "PS", "ASPIRIN"),
      drug(2001, 200, 2, "C", "METFORMIN"), // concomitant drugs keep their indication
      drug(2001, 200, 3, "SS", "XYZZY"), // unresolved: its indication gives no row
      drug(3001, 300, 1, "PS", "METFORMIN")
    ).toDS()
    val indications = Seq(
      FaersIndi(2001, 200, 1, "Pain", quarter),
      FaersIndi(2001, 200, 1, " pain ", quarter),
      FaersIndi(2001, 200, 2, "Type 2 diabetes mellitus", quarter),
      FaersIndi(2001, 200, 3, "Product used for unknown indication", quarter),
      FaersIndi(2001, 200, 9, "Orphan", quarter), // no drug with this sequence number
      FaersIndi(3001, 300, 1, "Polycystic ovaries", quarter),
      FaersIndi(1001, 100, 1, "Superseded", quarter)
    ).toDS()
    val cases = Seq(kept(200, 2001), kept(300, 3001)).toDS()
    CaseDetailTransforms.caseIndication(indications, drugs, cases, xref).collect().toSet shouldBe Set(
      CaseIndication(200L, aspirin, "PAIN"),
      CaseIndication(200L, metformin, "TYPE 2 DIABETES MELLITUS"),
      CaseIndication(300L, metformin, "POLYCYSTIC OVARIES")
    )
  }

  behavior of "CaseDetailTransforms.currentRows"

  it should "keep only the rows of versions in clean.case" in {
    val reactions = Seq(FaersReac(1001, 100, "A", quarter), FaersReac(1002, 100, "B", quarter)).toDS()
    val current = CaseDetailTransforms.currentRows(reactions, Seq(kept(100, 1002)).toDS())
    current.select($"pt").as[String].collect() shouldBe Array("B")
    current.columns.toSet shouldBe Set("primaryid", "caseid", "pt", "quarter")
  }
}
