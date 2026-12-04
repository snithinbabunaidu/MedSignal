package medsignal.clean.cases

import java.sql.Date

import medsignal.common.SparkTestSession
import medsignal.raw.faers.{FaersDeleted, FaersDemo}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class CaseDedupSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  /** A DEMO row; `primaryid` is the case id followed by the version, as in FAERS. */
  private def demo(
      caseid: Long,
      version: Int,
      quarter: String = "2024Q3",
      fda: Option[String] = Some("20240815"),
      init: Option[String] = Some("20240810"),
      age: Option[Double] = Some(40.0),
      ageCode: Option[String] = Some("YR"),
      sex: Option[String] = Some("F"),
      country: Option[String] = Some("US"),
      reporter: Option[String] = Some("MD")
  ): FaersDemo =
    FaersDemo(
      caseid * 10 + version,
      caseid,
      version,
      fda,
      init,
      None,
      age,
      ageCode,
      sex,
      country,
      reporter,
      quarter
    )

  private val noDeleted = Seq.empty[FaersDeleted]

  behavior of "CaseDedup"

  it should "leave one row when a case has two versions" in {
    val cases =
      CaseDedup.build(Seq(demo(100, 1, "2024Q1"), demo(100, 2, "2024Q2")).toDS(), noDeleted.toDS()).collect()
    cases should have length 1
    cases.head.caseid shouldBe 100L
    cases.head.caseversion shouldBe 2
    cases.head.primaryid shouldBe 1002L
  }

  it should "make a deleted case disappear" in {
    val rows = Seq(demo(100, 1), demo(200, 1), demo(200, 2)).toDS()
    val deleted =
      Seq(FaersDeleted(200L, "2025Q1"), FaersDeleted(200L, "2019Q1"), FaersDeleted(999L, "2025Q1")).toDS()
    CaseDedup.build(rows, deleted).map(_.caseid).collect() shouldBe Array(100L)
    CaseDedup.dropDeleted(rows, deleted).map(_.primaryid).collect().sorted shouldBe Array(1001L)
  }

  it should "keep a case with one version unchanged" in {
    CaseDedup.build(Seq(demo(100, 1)).toDS(), noDeleted.toDS()).collect() shouldBe Array(
      Case(
        100L,
        1001L,
        1,
        "2024Q3",
        Some(Date.valueOf("2024-08-15")),
        dateIsPartial = false,
        Some(40.0),
        Some("F"),
        Some("US"),
        Some("MD")
      )
    )
  }

  it should "give one row from the later quarter when the same version is in two quarters" in {
    val rows = Seq(
      demo(100, 3, "2024Q1", country = Some("CA")),
      demo(100, 3, "2024Q3", country = Some("US")),
      demo(100, 2, "2024Q4", country = Some("FR"))
    ).toDS()
    val kept = CaseDedup.latestVersions(rows).collect()
    kept should have length 1
    kept.head.quarter shouldBe "2024Q3"
    kept.head.occr_country shouldBe Some("US")
  }

  it should "choose the higher primaryid when version and quarter are the same" in {
    val low = demo(100, 3)
    val rows = Seq(low, low.copy(primaryid = 9999L), low.copy(primaryid = 5L)).toDS()
    CaseDedup.latestVersions(rows).map(_.primaryid).collect() shouldBe Array(9999L)
  }

  it should "convert age to years" in {
    CaseDedup.ageYears(Some(24.0), Some("MON")) shouldBe Some(2.0)
    CaseDedup.ageYears(Some(5.0), Some("DEC")) shouldBe Some(50.0)
    CaseDedup.ageYears(Some(300.0), Some("YR")) shouldBe None
    CaseDedup.ageYears(Some(73.0), Some("YR")) shouldBe Some(73.0)
    CaseDedup.ageYears(Some(73.0), Some(" yr ")) shouldBe Some(73.0)
    CaseDedup.ageYears(Some(365.25), Some("DY")) shouldBe Some(1.0)
    CaseDedup.ageYears(Some(52.18), Some("WK")) shouldBe Some(1.0)
    CaseDedup.ageYears(Some(8766.0), Some("HR")) shouldBe Some(1.0)
    CaseDedup.ageYears(Some(-1.0), Some("YR")) shouldBe None
    CaseDedup.ageYears(Some(40.0), Some("XX")) shouldBe None
    CaseDedup.ageYears(Some(40.0), None) shouldBe None
    CaseDedup.ageYears(None, Some("YR")) shouldBe None
    CaseDedup.caseOf(demo(1, 1, age = Some(24.0), ageCode = Some("MON"))).ageYears shouldBe Some(2.0)
  }

  it should "take the quarter of init_fda_dt" in {
    val row = demo(100, 1, "2024Q3", fda = Some("20240815"), init = Some("20230210"))
    val built = CaseDedup.caseOf(row)
    built.quarter shouldBe "2023Q1"
    built.receivedDate shouldBe Some(Date.valueOf("2024-08-15"))
  }

  it should "fall back to fda_dt when init_fda_dt is missing or unparseable" in {
    CaseDedup.caseOf(demo(100, 1, "2024Q3", fda = Some("20240402"), init = None)).quarter shouldBe "2024Q2"
    CaseDedup
      .caseOf(demo(100, 1, "2024Q3", fda = Some("20240402"), init = Some("unknown")))
      .quarter shouldBe "2024Q2"
  }

  it should "fall back to the file quarter when both dates are missing" in {
    val built = CaseDedup.caseOf(demo(100, 1, "2024Q3", fda = None, init = None))
    built.quarter shouldBe "2024Q3"
    built.receivedDate shouldBe None
    built.dateIsPartial shouldBe false
  }

  it should "flag a partial received date" in {
    val built = CaseDedup.caseOf(demo(100, 1, fda = Some("202408"), init = Some("2023")))
    built.receivedDate shouldBe Some(Date.valueOf("2024-08-01"))
    built.dateIsPartial shouldBe true
    built.quarter shouldBe "2023Q1"
  }

  it should "keep sex only when it is M or F, and trim country and reporter type" in {
    CaseDedup.caseOf(demo(1, 1, sex = Some("m"))).sex shouldBe Some("M")
    CaseDedup.caseOf(demo(1, 1, sex = Some("UNK"))).sex shouldBe None
    CaseDedup.caseOf(demo(1, 1, sex = None)).sex shouldBe None
    val built = CaseDedup.caseOf(demo(1, 1, country = Some(" US "), reporter = Some("  ")))
    built.country shouldBe Some("US")
    built.reporterType shouldBe None
  }
}
