package medsignal.clean.recalls

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.sql.Date

import medsignal.common.{Cadence, Delta, Reject, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.identity.Overrides
import medsignal.raw.recalls.RecallRaw
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.rxnorm.{RxNormIngredientMap, RxNormName}
import org.apache.spark.sql.{Dataset, Encoders}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RecallTransformsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val metformin = "6809"
  private val canagliflozin = "1373458"

  private lazy val seeded: Unit = {
    Delta.overwrite(
      Seq(
        RxNormName(metformin, "IN", "metformin", "RXNORM"),
        RxNormName("235743", "PIN", "metformin hydrochloride", "RXNORM"),
        RxNormName(canagliflozin, "IN", "canagliflozin", "RXNORM"),
        RxNormName("1545156", "BN", "Invokamet", "RXNORM")
      ).toDS(),
      Tables.raw("rxnorm_names")
    )
    Delta.overwrite(
      Seq(
        RxNormIngredientMap(metformin, metformin, "IN"),
        RxNormIngredientMap("235743", metformin, "PIN"),
        RxNormIngredientMap(canagliflozin, canagliflozin, "IN"),
        RxNormIngredientMap("1545156", canagliflozin, "BN"),
        RxNormIngredientMap("1545156", metformin, "BN")
      ).toDS(),
      Tables.raw("rxnorm_ingredient_map")
    )
    Delta.overwrite(formulary, Tables.raw("formulary"))
    Delta.overwrite(raw, Tables.raw("recall_raw"))
    val overrides = dataDir.resolve("reference").resolve(Overrides.FileName)
    Files.createDirectories(overrides.getParent)
    Files.write(overrides, "rawName,rxcui,note\n".getBytes(UTF_8))
    ()
  }

  private def formulary: Dataset[FormularyDrug] =
    Seq(FormularyDrug(canagliflozin, "canagliflozin", "SGLT2 inhibitor", "test")).toDS()

  private def raw: Dataset[RecallRaw] =
    spark.read.schema(Encoders.product[RecallRaw].schema).json(resource("S5/recall_raw.json")).as[RecallRaw]

  private lazy val result: (Array[RecallClean], Array[Reject]) = {
    seeded
    val (rows, rejects) = RecallTransforms.clean(raw, formulary, "run-1")
    (rows.collect(), rejects.collect())
  }

  private def row(number: String): RecallClean = result._1.find(_.recallNumber == number).get

  behavior of "RecallTransforms"

  it should "let the latest record of a recall win" in {
    val latest = RecallTransforms.latest(raw).filter($"recall_number" === "D-0001-2024").collect()
    latest.map(_.status) shouldBe Array("Terminated")
    row("D-0001-2024").status shouldBe "Terminated"
  }

  it should "parse dates" in {
    row("D-0002-2024").reportDate shouldBe Date.valueOf("2024-01-15")
    row("D-0002-2024").initiationDate shouldBe Some(Date.valueOf("2024-01-10"))
    row("D-0002-2024").terminationDate shouldBe None
    row("D-0001-2024").terminationDate shouldBe Some(Date.valueOf("2024-03-01"))
  }

  it should "leave an unparseable optional date empty" in {
    row("D-0004-2024").terminationDate shouldBe None
    RecallTransforms.parseDate("20240230") shouldBe None
  }

  it should "reject a bad report date" in {
    result._1.map(_.recallNumber) should not contain "D-0003-2024"
    result._2.filter(_.raw == "D-0003-2024").map(_.reason) shouldBe Array(RecallTransforms.BadReportDate)
  }

  it should "reject an empty recall number" in {
    result._2.map(_.reason) should contain(RecallTransforms.EmptyRecallNumber)
    result._2 should have length 2
    result._2.foreach { r =>
      r.source shouldBe "recalls"
      r.file shouldBe "raw.recall_raw"
      r.line shouldBe 0L
      r.runId shouldBe "run-1"
    }
  }

  it should "trim text fields and build the source link" in {
    row("D-0002-2024").classification shouldBe "Class I"
    row("D-0002-2024").sourceUrl shouldBe
      "https://api.fda.gov/drug/enforcement.json?search=recall_number:%22D-0002-2024%22"
  }

  it should "give a resolvable product its rxcui" in {
    row("D-0002-2024").rxcui shouldBe Some(metformin)
  }

  it should "keep an unresolved recall with an empty rxcui" in {
    row("D-0001-2024").rxcui shouldBe None
  }

  it should "prefer the formulary ingredient of a combination" in {
    row("D-0004-2024").rxcui shouldBe Some(canagliflozin)
  }

  it should "keep recallNumber unique" in {
    result._1.map(_.recallNumber).distinct should have length result._1.length.toLong
    result._1 should have length 3
  }

  behavior of "RecallTransforms.chooseRxcui"

  it should "take the earliest candidate that resolved, then a formulary ingredient, then the lowest number" in {
    val found = Seq(
      RecallIngredient("R", 2, "5"),
      RecallIngredient("R", 1, "900"),
      RecallIngredient("R", 1, "80"),
      RecallIngredient("R", 1, "1000")
    )
    RecallTransforms.chooseRxcui(found, Set.empty) shouldBe Some("80")
    RecallTransforms.chooseRxcui(found, Set("1000", "900")) shouldBe Some("900")
    RecallTransforms.chooseRxcui(Nil, Set("1")) shouldBe None
  }

  behavior of "RecallStage"

  it should "write clean.recall and the rejects, and be registered as clean.recall" in {
    seeded
    val stage = StageRunner.load("clean.recall")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Weekly, Cadence.Full))
    val counts = stage.map(_.run(testContext(Cadence.Full)))
    counts shouldBe Right(StageResult(6L, 3L, 2L))
    Delta.read[RecallClean](Tables.clean("recall")).count() shouldBe 3L
    Delta.read[Reject](Tables.ops("rejects")).filter($"source" === "recalls").count() shouldBe 2L
  }
}
