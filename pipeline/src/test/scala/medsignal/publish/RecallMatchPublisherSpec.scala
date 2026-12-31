package medsignal.publish

import java.sql.Date

import medsignal.common.SparkTestSession
import medsignal.results.recall.{Recall, RecallCode, RecallReading, RecallText}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class RecallMatchPublisherSpec extends AnyFlatSpec with Matchers with SparkTestSession {

  import spark.implicits._

  private def recall(number: String, onFormulary: Boolean) =
    Recall(
      number,
      None,
      "Class II",
      "Ongoing",
      "reason",
      "product",
      "firm",
      None,
      Date.valueOf("2024-09-11"),
      None,
      "url",
      onFormulary
    )

  behavior of "the recall matching publishers"

  it should "publish every read recall, on the formulary or not, with its code text" in {
    val out = RecallNoticePublisher.joined(
      Seq(recall("D-1", onFormulary = false), recall("D-2", onFormulary = true)).toDS(),
      Seq(RecallReading("D-1", "Ongoing", 1, 2, allLots = false, lotRange = false, None)).toDS(),
      Seq(RecallText("D-1", "Lot A1")).toDS()
    )
    out.columns.toSeq shouldBe new RecallNoticePublisher().columns
    out.collect().map(r => (r.getString(0), r.getString(6))) shouldBe Array(("D-1", "Lot A1"))
  }

  it should "publish NDCs with their product, and lots without one" in {
    val codes = Seq(
      RecallCode("D-1", "ndc11", "00591217019", "code_info", "0591-2170-19", 4),
      RecallCode("D-1", "ndc10", "3321678092", "code_info", "3321678092", 4),
      RecallCode("D-1", "lot", "A1", "code_info", "A1", 0)
    ).toDS()
    val out = RecallCodePublisher.rows(codes)
    out.columns.toSeq shouldBe new RecallCodePublisher().columns
    out.collect().map(r => (r.getString(1), Option(r.getString(3)))).toSet shouldBe
      Set(("ndc11", Some("005912170")), ("ndc10", None), ("lot", None))
  }
}
