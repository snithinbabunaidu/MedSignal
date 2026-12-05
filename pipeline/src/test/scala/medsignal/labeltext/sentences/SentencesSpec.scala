package medsignal.labeltext.sentences

import java.sql.Date

import medsignal.clean.labels.LabelVersion
import medsignal.common.SparkTestSession
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.{Dataset, Encoders}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class SentencesSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def sections: Dataset[LabelSection] =
    spark.read
      .schema(Encoders.product[LabelSection].schema)
      .json(resource("L1/sections.jsonl"))
      .as[LabelSection]

  private def versions: Dataset[LabelVersion] =
    Seq(
      LabelVersion("set-1", 1, "6809", Date.valueOf("2024-01-01"), true, true, true),
      LabelVersion("set-3", 2, "6809", Date.valueOf("2024-01-01"), false, true, false)
    ).toDS()

  private lazy val selected: (Array[LabelSection], Array[medsignal.common.Reject]) = {
    val (kept, rejects) = Sentences.select(sections, versions, "run-1")
    (kept.collect(), rejects.collect())
  }

  behavior of "Sentences.select"

  it should "select only the searched codes" in {
    selected._1.map(_.loinc) should not contain "34067-9"
    selected._1.map(s => (s.setId, s.loinc)).toSet shouldBe Set(
      ("set-1", "34084-4"),
      ("set-1", "34066-1"),
      ("set-3", "34071-1")
    )
  }

  it should "drop sections with no label version" in {
    selected._1.map(_.setId) should not contain "set-2"
    selected._2.map(_.raw).filter(_.startsWith("set-2")) shouldBe empty
  }

  it should "reject a blank section" in {
    selected._2.map(r => (r.raw, r.reason)) shouldBe Array(("set-1:1:43685-7", Sentences.EmptyText))
    selected._2.head.source shouldBe "label_section"
    selected._2.head.file shouldBe "label_section"
    selected._2.head.line shouldBe 0L
    selected._2.head.runId shouldBe "run-1"
  }

  it should "keep the longest of duplicate sections and reject the others" in {
    val dup = sections.filter($"loinc" === "34066-1").map(_.copy(text = "Short text."))
    val (kept, rejects) = Sentences.select(sections.union(dup), versions, "run-2")
    kept.filter($"loinc" === "34066-1").collect().map(_.text.length).toSeq shouldBe Seq(
      sections.filter($"loinc" === "34066-1").head().text.length
    )
    rejects.collect().map(r => (r.raw, r.reason)) should contain(("set-1:1:34066-1", Sentences.Duplicate))
  }

  behavior of "Sentences.split"

  it should "reproduce every sentence from the stored text by its offsets" in {
    val kept = Sentences.select(sections, versions, "run-1")._1
    val out = Sentences.split(kept).collect()
    out should not be empty
    val texts = kept.collect().map(s => (s.setId, s.version, s.loinc) -> s.text).toMap
    out.foreach { s =>
      texts((s.setId, s.version, s.loinc)).substring(s.startOffset, s.endOffset) shouldBe s.text
    }
  }

  it should "number sentences from 0 within each section" in {
    val out = Sentences.split(Sentences.select(sections, versions, "run-1")._1).collect()
    out.groupBy(s => (s.setId, s.version, s.loinc)).values.foreach { group =>
      group.map(_.sentenceIndex).sorted.toSeq shouldBe group.indices
    }
    out.filter(_.loinc == "34066-1").map(_.text).toSeq shouldBe Seq(
      "WARNING: LACTIC ACIDOSIS",
      "Postmarketing cases of metformin-associated lactic acidosis have resulted in death.",
      "Risk factors include renal impairment (e.g. eGFR below 30)."
    )
  }

  behavior of "Loinc"

  it should "list the six searched codes in priority order" in {
    Loinc.searched shouldBe Seq("34066-1", "43685-7", "34071-1", "42232-9", "34084-4", "34073-7")
    Loinc.priority("34066-1") shouldBe 0
    Loinc.priority("34067-9") shouldBe 6
  }
}
