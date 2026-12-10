package medsignal.advanced.exposure

import medsignal.clean.casedetail.CaseDrug
import org.apache.spark.sql.Dataset
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ExposureRatesSpec extends AnyFlatSpec with should.Matchers with ExposureFixture {

  import ExposureFixture._
  import spark.implicits._

  /** Claims given directly, so that the rates do not depend on the identity step. */
  private def claims: Dataset[DrugYearClaims] = Seq(
    DrugYearClaims(Metformin, 2023, 250000L),
    DrugYearClaims(Metformin, 2024, 300000L),
    DrugYearClaims(Canagliflozin, 2023, 45000L),
    DrugYearClaims(Sitagliptin, 2024, 900L)
  ).toDS()

  private def byDrug(drugs: Dataset[CaseDrug] = caseDrug): Set[Exposure] =
    ExposureRates.byDrug(cases, drugs, claims, MinClaims).collect().toSet

  private val expectedByDrug = Set(
    Exposure(Metformin, 2023, 250000L, Some(2.0)),
    Exposure(Metformin, 2024, 300000L, Some(1 * 100000.0 / 300000L)),
    Exposure(Canagliflozin, 2023, 45000L, Some(2 * 100000.0 / 45000L)),
    Exposure(Sitagliptin, 2024, 900L, None)
  )

  behavior of "ExposureRates"

  it should "count a case once per drug and year" in {
    // cases 1 and 2 named twice for metformin: still five metformin cases in 2023
    val repeated = caseDrug.union(Seq(CaseDrug(1L, Metformin, "SS"), CaseDrug(2L, Metformin, "SS")).toDS())
    byDrug(repeated) shouldBe expectedByDrug
    // case 1 has two drugs and counts for each of them
    byDrug().find(e => e.rxcui == Canagliflozin).flatMap(_.reportsPer100kClaims) shouldBe
      Some(2 * 100000.0 / 45000L)
  }

  it should "compute the rate as reports times 100000 over claims" in {
    ExposureRates.rate(reports = 5L, totalClaims = 250000L, minClaims = MinClaims) shouldBe Some(2.0)
    byDrug() should contain(Exposure(Metformin, 2023, 250000L, Some(2.0)))
  }

  it should "leave the rate empty below minClaims" in {
    ExposureRates.rate(3L, 999L, MinClaims) shouldBe None
    ExposureRates.rate(3L, 1000L, MinClaims) shouldBe Some(300.0)
    ExposureRates.rate(3L, 0L, 0L) shouldBe None
    byDrug() should contain(Exposure(Sitagliptin, 2024, 900L, None))
    // the threshold is a setting: at 500 the same drug year has a rate
    ExposureRates.byDrug(cases, caseDrug, claims, 500L).collect() should contain(
      Exposure(Sitagliptin, 2024, 900L, Some(1 * 100000.0 / 900L))
    )
  }

  it should "give no row for a year without Part D data" in {
    val rows = byDrug()
    rows shouldBe expectedByDrug
    rows.map(_.year) should not contain 2022 // case 7
    rows.map(_.rxcui) should not contain "999" // case 10: a drug Part D does not list
  }

  it should "count only cases with the term in a signal rate" in {
    val rows = ExposureRates.bySignal(cases, caseDrug, caseReaction, signalPairs, claims, MinClaims).collect()
    rows.toSet shouldBe Set(
      // metformin has five cases in 2023; three of them have lactic acidosis
      SignalExposure(Metformin, "LACTIC ACIDOSIS", 2023, Some(3 * 100000.0 / 250000L)),
      SignalExposure(Metformin, "LACTIC ACIDOSIS", 2024, Some(1 * 100000.0 / 300000L)),
      SignalExposure(Canagliflozin, "KETOACIDOSIS", 2023, Some(1 * 100000.0 / 45000L)),
      SignalExposure(Sitagliptin, "PANCREATITIS", 2024, None)
    )
    rows should have length 4
  }

  it should "leave out a drug and reaction that are not a signal" in {
    val rows = ExposureRates.bySignal(cases, caseDrug, caseReaction, signalPairs, claims, MinClaims).collect()
    // metformin with nausea (cases 1 and 3), and canagliflozin with lactic acidosis (case 1)
    rows.map(s => (s.rxcui, s.term)) should contain noneOf (
      (Metformin, "NAUSEA"),
      (Canagliflozin, "LACTIC ACIDOSIS")
    )
  }
}
