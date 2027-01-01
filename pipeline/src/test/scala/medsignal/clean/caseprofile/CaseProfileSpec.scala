package medsignal.clean.caseprofile

import java.nio.charset.StandardCharsets
import java.nio.file.Files

import medsignal.clean.cases.Case
import medsignal.common.{Delta, SparkTestSession}
import medsignal.raw.faers.{FaersDrug, FaersSender, FaersSenderStage}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class CaseProfileSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def aCase(caseid: Long): Case =
    Case(caseid, caseid * 10 + 1, 1, "2024Q1", None, dateIsPartial = false, None, None, None, None)

  private def drug(primaryid: Long, seq: Int, name: String, ingredient: Option[String]): FaersDrug =
    FaersDrug(primaryid, primaryid / 10, seq, "PS", name, ingredient, "2024Q1")

  behavior of "CaseProfileStage.build"

  it should "count each drug of the kept version once and take its sender" in {
    val drugs = Seq(
      drug(11, 1, "Glucophage", Some("METFORMIN")),
      drug(11, 2, "metformin", Some("Metformin")),
      drug(11, 3, "aspirin", None),
      drug(19, 1, "an older version", None)
    )
    val senders = Seq(FaersSender(11, "PFIZER", "2024Q1"), FaersSender(11, "PFIZER", "2024Q2"))
    CaseProfileStage
      .build(Seq(aCase(1), aCase(2)).toDS(), drugs.toDS(), senders.toDS())
      .collect()
      .toSet shouldBe Set(CaseProfile(1, Some("PFIZER"), 2L), CaseProfile(2, None, 0L))
  }

  behavior of "FaersSenderStage"

  it should "read the sender column of each DEMO file, leaving blank senders out" in {
    val folder = dataDir.resolve("raw/faers/2024Q1")
    Files.createDirectories(folder)
    val demo = "primaryid$caseid$mfr_sndr$lit_ref\n11$1$ Teva $\"a quoted ref\n21$2$$x\n"
    Files.write(folder.resolve("DEMO.txt"), demo.getBytes(StandardCharsets.UTF_8))
    new FaersSenderStage().run(testContext()).rowsOut shouldBe 1L
    Delta.read[FaersSender](FaersSenderStage.TablePath).collect().toSeq shouldBe
      Seq(FaersSender(11, "TEVA", "2024Q1"))
  }
}
