package medsignal.incremental.faers

import medsignal.clean.casedetail.{CaseDrug, CaseIndication, CaseOutcome, CaseReaction}
import medsignal.clean.cases.Case
import medsignal.common.{Delta, SparkTestSession, Tables}
import medsignal.raw.faers.{FaersDeleted, FaersDemo}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class CaseMergeSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def aCase(caseid: Long, version: Int, country: String = "US"): Case =
    Case(
      caseid,
      caseid * 10 + version,
      version,
      "2024Q1",
      None,
      dateIsPartial = false,
      None,
      None,
      Some(country),
      None
    )

  private def demo(caseid: Long, version: Int, quarter: String = "2024Q2"): FaersDemo =
    FaersDemo(
      caseid * 10 + version,
      caseid,
      version,
      Some("20240410"),
      Some("20240405"),
      None,
      None,
      None,
      None,
      Some("US"),
      None,
      quarter
    )

  private def merged(candidates: Seq[Case], current: Seq[Case]): Seq[Case] =
    CaseMerge.newer(candidates.toDS(), current.toDS()).collect().toSeq.sortBy(_.caseid)

  behavior of "CaseMerge.newer"

  it should "let a newer version replace the case" in {
    merged(Seq(aCase(100, 2)), Seq(aCase(100, 1))) shouldBe Seq(aCase(100, 2))
  }

  it should "ignore an older version that arrives later" in {
    merged(Seq(aCase(100, 1)), Seq(aCase(100, 2))) shouldBe empty
  }

  it should "insert a new case" in {
    merged(Seq(aCase(200, 1)), Seq(aCase(100, 1))) shouldBe Seq(aCase(200, 1))
    merged(Seq(aCase(200, 1)), Seq.empty) shouldBe Seq(aCase(200, 1))
  }

  it should "take the row of the later file when the version is the same, as S1 does" in {
    merged(Seq(aCase(100, 3, country = "CA")), Seq(aCase(100, 3, country = "US"))) shouldBe
      Seq(aCase(100, 3, country = "CA"))
  }

  behavior of "CaseMerge.candidates"

  it should "keep the highest version of the quarter and drop cases on any deleted list" in {
    val rows = Seq(demo(100, 1), demo(100, 2), demo(200, 1), demo(300, 1)).toDS()
    val deleted = Seq(FaersDeleted(200L, "2019Q1"), FaersDeleted(999L, "2024Q2")).toDS()
    CaseMerge
      .candidates(rows, deleted)
      .collect()
      .map(c => (c.caseid, c.caseversion, c.primaryid))
      .sortBy(_._1) shouldBe
      Array((100L, 2, 1002L), (300L, 1, 3001L))
  }

  behavior of "CaseMerge.merge and deleteCases"

  private val detailTables = Seq("case_drug", "case_reaction", "case_outcome", "case_indication")

  it should "replace a case with its newer version in the table, and insert a new one" in {
    val path = Tables.clean("case")
    Delta.overwrite(Seq(aCase(100, 1), aCase(150, 1)).toDS(), path)
    CaseMerge.merge(Seq(aCase(100, 2), aCase(200, 1)).toDS(), path)
    Delta.read[Case](path).collect().sortBy(_.caseid).toSeq shouldBe Seq(
      aCase(100, 2),
      aCase(150, 1),
      aCase(200, 1)
    )
  }

  it should "make a deleted case disappear from case and from every detail table" in {
    Delta.overwrite(Seq(aCase(100, 1), aCase(200, 1)).toDS(), Tables.clean("case"))
    Delta.overwrite(
      Seq(CaseDrug(100, "1", "PS"), CaseDrug(200, "1", "PS"), CaseDrug(200, "2", "SS")).toDS(),
      Tables.clean("case_drug")
    )
    Delta.overwrite(
      Seq(CaseReaction(100, "RASH"), CaseReaction(200, "RASH")).toDS(),
      Tables.clean("case_reaction")
    )
    Delta.overwrite(Seq(CaseOutcome(100, "HO"), CaseOutcome(200, "DE")).toDS(), Tables.clean("case_outcome"))
    Delta.overwrite(
      Seq(CaseIndication(100, "1", "PAIN"), CaseIndication(200, "1", "PAIN")).toDS(),
      Tables.clean("case_indication")
    )

    val gone = Seq(200L, 200L, 999L).toDF("caseid")
    (Seq("case") ++ detailTables).foreach(table => CaseMerge.deleteCases(Tables.clean(table), gone))

    (Seq("case") ++ detailTables).foreach { table =>
      val ids =
        spark.read.format("delta").load(Tables.clean(table)).select($"caseid").as[Long].collect().toSeq
      withClue(table)(ids shouldBe Seq(100L))
    }
    // deleting again changes nothing
    CaseMerge.deleteCases(Tables.clean("case"), gone)
    Delta.read[Case](Tables.clean("case")).count() shouldBe 1L
  }

  it should "leave a table that does not exist alone" in {
    CaseMerge.deleteCases(Tables.clean("no_such_table"), Seq(1L).toDF("caseid"))
    Delta.exists(Tables.clean("no_such_table")) shouldBe false
  }
}
