package medsignal.advanced.exposure

import medsignal.identity.DrugXref
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ClaimsByDrugSpec extends AnyFlatSpec with should.Matchers with ExposureFixture {

  import ExposureFixture._
  import spark.implicits._

  private def claims: Set[DrugYearClaims] = ClaimsByDrug.claims(partd, xref).collect().toSet

  behavior of "ClaimsByDrug"

  it should "sum brands of one generic" in {
    val oneGeneric = partd.filter(p => p.genericName == "Metformin HCl" && p.year == 2023)
    oneGeneric.count() shouldBe 2L
    ClaimsByDrug.claims(oneGeneric, xref).collect().toSeq shouldBe Seq(
      DrugYearClaims(Metformin, 2023, 250000L)
    )
  }

  it should "keep years apart" in {
    claims.filter(_.rxcui == Metformin).map(c => c.year -> c.totalClaims) shouldBe
      Set(2023 -> 255000L, 2024 -> 300000L)
  }

  it should "drop unresolved names and count them" in {
    claims shouldBe Set(
      DrugYearClaims(Metformin, 2023, 255000L),
      DrugYearClaims(Metformin, 2024, 300000L),
      DrugYearClaims(Canagliflozin, 2023, 45000L),
      DrugYearClaims(Sitagliptin, 2024, 900L)
    )
    val coverage = ClaimsByDrug.coverage(partd, xref)
    coverage shouldBe NameCoverage(names = 5L, resolvedNames = 4L, claims = 596600L, resolvedClaims = 595900L)
    coverage.unresolvedNames shouldBe 1L
  }

  it should "give the claims of a combination to each ingredient" in {
    val combination = partd.filter(_.genericName == "Canagliflozin/Metformin HCl")
    ClaimsByDrug.claims(combination, xref).collect().toSet shouldBe
      Set(DrugYearClaims(Canagliflozin, 2023, 5000L), DrugYearClaims(Metformin, 2023, 5000L))
  }

  it should "treat a name that has no row in drug_xref as unresolved" in {
    val none = spark.emptyDataset[DrugXref]
    ClaimsByDrug.claims(partd, none).collect() shouldBe empty
    ClaimsByDrug.coverage(partd, none) shouldBe NameCoverage(5L, 0L, 596600L, 0L)
  }

  it should "report nothing for an empty Part D table" in {
    ClaimsByDrug.coverage(partd.filter(_.year == 1999), xref) shouldBe NameCoverage(0L, 0L, 0L, 0L)
  }
}
