package medsignal.common

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RunManifestSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  behavior of "RunManifest"

  it should "have nothing loaded before any record" in {
    RunManifest.loaded("faers") shouldBe empty
    RunManifest.watermark("faers") shouldBe None
  }

  it should "return the unit after record" in {
    RunManifest.record("faers", "2024Q1", "abc", Some("2024Q1"))
    RunManifest.loaded("faers") shouldBe Set("2024Q1")
  }

  it should "keep loaded units per source" in {
    RunManifest.record("dailymed", "set-1:3", "def", Some("20240105"))
    RunManifest.loaded("faers") shouldBe Set("2024Q1")
    RunManifest.loaded("dailymed") shouldBe Set("set-1:3")
  }

  it should "return the greatest watermark" in {
    RunManifest.record("faers", "2024Q3", "ghi", Some("2024Q3"))
    RunManifest.record("faers", "2024Q2", "jkl", Some("2024Q2"))
    RunManifest.record("faers", "extra", "mno", None)
    RunManifest.watermark("faers") shouldBe Some("2024Q3")
  }

  it should "have no watermark for an unknown source" in {
    RunManifest.watermark("nobody") shouldBe None
  }

  it should "store the checksum and a load time with each entry" in {
    val entries = Delta.read[ManifestEntry](Tables.ops("run_manifest")).collect()
    val q1 = entries.filter(e => e.source == "faers" && e.unit == "2024Q1")
    q1.map(_.checksum) shouldBe Array("abc")
    entries.map(_.loadedAt.getTime).min should be > 0L
  }
}
