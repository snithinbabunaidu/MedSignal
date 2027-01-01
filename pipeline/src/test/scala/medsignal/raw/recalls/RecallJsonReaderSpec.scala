package medsignal.raw.recalls

import java.nio.file.{Files, Paths}

import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class RecallJsonReaderSpec extends AnyFlatSpec with Matchers with SparkTestSession {

  private def read(names: String*): RecallPull =
    RecallJsonReader.read(names.map(n => resource(s"I7/$n")), testContext())

  private def rows: Map[String, RecallRaw] =
    read("bulk.json").rows.collect().map(r => r.recall_number -> r).toMap

  behavior of "RecallJsonReader"

  it should "read five records from the bulk fixture" in {
    val pull = read("bulk.json")
    pull.read shouldBe 6L
    pull.rows.count() shouldBe 5L
  }

  it should "make a record without recall_number one reject with the record as raw" in {
    val rejects = read("bulk.json").rejects.collect()
    rejects.map(r => (r.source, r.line, r.reason)) shouldBe Array(("recalls", 0L, "missing recall_number"))
    rejects.head.raw should include("\"recalling_firm\"")
    rejects.head.file should endWith("bulk.json")
  }

  it should "reject an empty recall_number, which openFDA has too" in {
    val file = dataDir.resolve("empty_key.json")
    Files.writeString(
      file,
      Files.readString(Paths.get(resource("I7/api_page1.json"))).replace("D-0572-2024", "")
    )
    val pull = RecallJsonReader.read(Seq(file.toString), testContext())
    pull.rejects.collect().map(_.reason) shouldBe Array("missing recall_number")
    pull.rows.count() shouldBe 1L
  }

  it should "reject a bad record once when two files hold it" in {
    val copy = dataDir.resolve("copy.json")
    Files.copy(Paths.get(resource("I7/bulk.json")), copy)
    val pull = RecallJsonReader.read(Seq(resource("I7/bulk.json"), copy.toString), testContext())
    pull.rejects.count() shouldBe 1L
    pull.rows.count() shouldBe 5L
  }

  it should "read a missing termination_date as None" in {
    rows("D-0572-2024").termination_date shouldBe None
    rows("D-0179-2024").termination_date shouldBe Some("20240929")
  }

  it should "carry code_info over, and read a missing one as None" in {
    rows("D-0179-2024").code_info shouldBe Some("Lot #: A123, Exp 09/2025; NDC 0000-0000-01")
    rows("D-0179-2024").more_code_info shouldBe None
    rows.values.count(_.code_info.isEmpty) shouldBe 3
  }

  it should "give an empty rxcui list when openfda has none" in {
    rows("D-0572-2024").openfda_rxcui shouldBe empty
  }

  it should "carry openfda.rxcui over" in {
    rows("D-0179-2024").openfda_rxcui should (have length 7 and contain("854235"))
  }

  it should "make a broken file one reject" in {
    val pull = read("broken.json", "api_page1.json")
    pull.rejects.collect().map(r => (r.reason, r.raw)) shouldBe Array(("unparseable file", ""))
    pull.rows.count() shouldBe 2L
  }
}
