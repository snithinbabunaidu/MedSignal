package medsignal.labeltext.eval

import medsignal.common.SparkTestSession
import medsignal.labeltext.labeled.LabeledReaction
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class DriftSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def row(version: Int, term: String, extractor: String, negated: Boolean = false) =
    LabeledReaction("s1", version, term, extractor, "34084-4", "p", 0, 1, negated)

  behavior of "Drift"

  it should "report a term added in a newer label version" in {
    val rows = Seq(row(1, "NAUSEA", "e1"), row(2, "NAUSEA", "e1"), row(2, "PANCREATITIS", "e1")).toDS()
    Drift.labelVersions(rows, "e1", "r").collect().toSeq shouldBe Seq(
      ExtractionDrift("label_version", "s1", 1, 2, "e1", "e1", "PANCREATITIS", "absent", "labeled", "r")
    )
  }

  it should "compare each version with the next higher version present" in {
    val rows =
      Seq(row(1, "RASH", "e1"), row(3, "NAUSEA", "e1"), row(7, "NAUSEA", "e1", negated = true)).toDS()
    Drift
      .labelVersions(rows, "e1", "r")
      .collect()
      .map(d => (d.fromVersion, d.toVersion, d.term, d.fromStatus, d.toStatus))
      .toSet shouldBe Set(
      (1, 3, "RASH", "labeled", "absent"),
      (1, 3, "NAUSEA", "absent", "labeled"),
      (3, 7, "NAUSEA", "labeled", "negated")
    )
  }

  it should "report a flip between extractor versions" in {
    val rows = Seq(row(1, "PANCREATITIS", "e1", negated = true), row(1, "PANCREATITIS", "e2")).toDS()
    Drift.extractorVersions(rows, "e1", "e2", "r").collect().toSeq shouldBe Seq(
      ExtractionDrift("extractor_version", "s1", 1, 1, "e1", "e2", "PANCREATITIS", "negated", "labeled", "r")
    )
  }

  it should "report nothing when nothing changed" in {
    val rows =
      Seq(row(1, "NAUSEA", "e1"), row(2, "NAUSEA", "e1"), row(1, "NAUSEA", "e2"), row(2, "NAUSEA", "e2"))
        .toDS()
    Drift.labelVersions(rows, "e2", "r").count() shouldBe 0L
    Drift.extractorVersions(rows, "e1", "e2", "r").count() shouldBe 0L
  }

  it should "compare extractor versions only on label versions present under both" in {
    val rows = Seq(row(1, "NAUSEA", "e1"), row(2, "RASH", "e2")).toDS()
    Drift.extractorVersions(rows, "e1", "e2", "r").count() shouldBe 0L
  }
}
