package medsignal.backtest.asof

import java.sql.Date

import medsignal.clean.cases.Case
import medsignal.clean.labels.LabelVersion
import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class AsOfInputsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def aCase(caseid: Long, quarter: String, caseversion: Int): Case =
    Case(caseid, caseid * 10L, caseversion, quarter, None, dateIsPartial = false, None, None, None, None)

  private def label(
      setId: String,
      version: Int,
      effective: String,
      reference: Boolean,
      brand: Boolean = false,
      single: Boolean = true,
      rxcui: String = "111"
  ): LabelVersion =
    LabelVersion(setId, version, rxcui, Date.valueOf(effective), brand, single, reference)

  /** The (`setId`, `version`) of the reference label as of the end of the quarter, per ingredient. */
  private def reference(all: Seq[LabelVersion], q: String): Map[String, (String, Int)] =
    AsOfInputs.labelVersions(all, q).filter(_.isReference).map(v => v.rxcui -> ((v.setId, v.version))).toMap

  behavior of "AsOfInputs.cases"

  it should "exclude cases after the quarter" in {
    val all = Seq(aCase(1L, "2020Q1", 1), aCase(2L, "2020Q2", 1), aCase(3L, "2020Q3", 1)).toDS()
    AsOfInputs.cases(all, "2020Q2").map(_.caseid).collect().toSet shouldBe Set(1L, 2L)
  }

  it should "include a case first received in the quarter and followed up later" in {
    // the row carries the content of version 3, sent later, but the case was first received in 2020Q2
    val all = Seq(aCase(7L, "2020Q2", 3)).toDS()
    AsOfInputs.cases(all, "2020Q2").map(_.caseid).collect().toSeq shouldBe Seq(7L)
    AsOfInputs.cases(all, "2020Q1").count() shouldBe 0L
  }

  behavior of "AsOfInputs.labelVersions"

  it should "pick the reference version current at the quarter end when several exist" in {
    val all = Seq(
      label("ref", 1, "2019-05-01", reference = true),
      label("ref", 2, "2020-02-10", reference = true),
      label("ref", 3, "2020-08-20", reference = true),
      label("other", 9, "2020-03-01", reference = false)
    )
    reference(all, "2020Q1") shouldBe Map("111" -> (("ref", 2)))
    reference(all, "2020Q2") shouldBe Map("111" -> (("ref", 2)))
    reference(all, "2020Q3") shouldBe Map("111" -> (("ref", 3)))
    // one row at most is the reference; every version known by then is returned
    AsOfInputs.labelVersions(all, "2020Q3").count(_.isReference) shouldBe 1
    AsOfInputs.labelVersions(all, "2020Q3").length shouldBe 4
  }

  it should "exclude a version effective one day after the quarter end" in {
    val all =
      Seq(label("ref", 1, "2020-01-15", reference = true), label("ref", 2, "2020-07-01", reference = true))
    AsOfInputs.labelVersions(all, "2020Q2").map(_.version) shouldBe Seq(1)
  }

  it should "include a version effective on the last day of the quarter" in {
    val all =
      Seq(label("ref", 1, "2020-01-15", reference = true), label("ref", 2, "2020-06-30", reference = true))
    reference(all, "2020Q2") shouldBe Map("111" -> (("ref", 2)))
  }

  it should "fall back to the latest single-ingredient label when today's reference did not exist yet" in {
    val all = Seq(
      label("ref", 1, "2021-03-01", reference = true),
      label("older", 4, "2019-06-01", reference = false),
      label("newer", 2, "2020-04-01", reference = false),
      label("combo", 7, "2020-05-01", reference = false, single = false)
    )
    reference(all, "2020Q2") shouldBe Map("111" -> (("newer", 2)))
    reference(all, "2021Q1") shouldBe Map("111" -> (("ref", 1)))
  }

  it should "prefer a brand label, then the lowest setId, among single-ingredient labels of the same day" in {
    val sameDay = Seq(
      label("b-generic", 1, "2020-04-01", reference = false),
      label("c-brand", 1, "2020-04-01", reference = false, brand = true),
      label("a-generic", 1, "2020-04-01", reference = false)
    )
    reference(sameDay, "2020Q2") shouldBe Map("111" -> (("c-brand", 1)))
    reference(sameDay.filterNot(_.isBrand), "2020Q2") shouldBe Map("111" -> (("a-generic", 1)))
  }

  it should "give no reference label to a drug with no version yet, or with combination labels only" in {
    val all = Seq(
      label("ref", 1, "2020-09-01", reference = true),
      label("combo", 1, "2020-01-01", reference = false, single = false, rxcui = "222")
    )
    reference(all, "2020Q2") shouldBe empty
    AsOfInputs.labelVersions(all, "2020Q2").map(_.setId) shouldBe Seq("combo")
    AsOfInputs.labelVersions(all, "not a quarter") shouldBe empty
  }
}
