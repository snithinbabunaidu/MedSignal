package medsignal.results.recall

import medsignal.common.{Cadence, Delta, SparkTestSession, StageRunner, Tables}
import medsignal.raw.recalls.RecallRaw
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class RecallCodesSpec extends AnyFlatSpec with Matchers with SparkTestSession {

  import spark.implicits._

  private def raw(number: String, status: String, product: String, codes: Option[String]) =
    RecallRaw(
      number,
      "Class II",
      status,
      "reason",
      product,
      "firm",
      "20240901",
      "20240911",
      None,
      Nil,
      codes,
      None
    )

  behavior of "RecallCodesStage"

  it should "write the identifiers and one reading for each recall" in {
    Delta.overwrite(
      Seq(
        raw("D-1", "Ongoing", "Tablets NDC 0591-2170-19", Some("Lot AB123, CD456")),
        raw("D-2", "Terminated", "Hand soap", Some("All lots")),
        raw("D-3", "Ongoing", "Cream", None)
      ).toDS(),
      Tables.raw("recall_raw")
    )
    val result = StageRunner.load("results.recall_code").map(_.run(testContext(Cadence.Weekly)))
    result.map(r => (r.rowsIn, r.rowsOut)) shouldBe Right((3L, 3L))

    Delta.read[RecallCode](RecallCodes.path).collect().map(c => (c.recallNumber, c.value)).toSet shouldBe
      Set("D-1" -> "00591217019", "D-1" -> "AB123", "D-1" -> "CD456")
    val readings = Delta.read[RecallReading](RecallCodes.readingPath)
    readings.collect().map(r => r.recallNumber -> ((r.ndcs, r.lots, r.allLots))).toMap shouldBe Map(
      "D-1" -> ((1, 2, false)),
      "D-2" -> ((0, 0, true)),
      "D-3" -> ((0, 0, false))
    )
    Delta
      .read[RecallText](RecallCodes.textPath)
      .collect()
      .map(x => x.recallNumber -> x.codeText)
      .toMap shouldBe Map("D-1" -> "Lot AB123, CD456", "D-2" -> "All lots", "D-3" -> "")
    val report = RecallCodesReport.lines(readings)
    report should contain("all: 3 recalls")
    report should contain("open: 2 recalls")
    report should contain("  with an NDC: 1 of 3 (33.3%)")
  }
}
