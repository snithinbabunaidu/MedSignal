package medsignal.clean.labels

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.sql.Date

import medsignal.common.{Cadence, Delta, Reject, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.identity.Overrides
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.rxnorm.{RxNormIngredientMap, RxNormName}
import org.apache.spark.sql.{Dataset, Encoders}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class LabelVersionsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val metformin = "6809"
  private val canagliflozin = "1373458"
  private val sitagliptin = "593411"

  private def sections: Dataset[LabelSection] =
    spark.read
      .schema(Encoders.product[LabelSection].schema)
      .json(resource("S4/label_section.jsonl"))
      .as[LabelSection]

  private val formulary = Seq(
    FormularyDrug(canagliflozin, "canagliflozin", "SGLT2 inhibitor", "test"),
    FormularyDrug(sitagliptin, "sitagliptin", "DPP-4 inhibitor", "test")
  )

  private lazy val seeded: Unit = {
    Delta.overwrite(
      Seq(
        RxNormName(metformin, "IN", "metformin", "RXNORM"),
        RxNormName("235743", "PIN", "metformin hydrochloride", "RXNORM"),
        RxNormName(canagliflozin, "IN", "canagliflozin", "RXNORM"),
        RxNormName(sitagliptin, "IN", "sitagliptin", "RXNORM")
      ).toDS(),
      Tables.raw("rxnorm_names")
    )
    Delta.overwrite(
      Seq(
        RxNormIngredientMap(metformin, metformin, "IN"),
        RxNormIngredientMap("235743", metformin, "PIN"),
        RxNormIngredientMap(canagliflozin, canagliflozin, "IN"),
        RxNormIngredientMap(sitagliptin, sitagliptin, "IN")
      ).toDS(),
      Tables.raw("rxnorm_ingredient_map")
    )
    Delta.overwrite(formulary.toDS(), Tables.raw("formulary"))
    Delta.overwrite(sections, Tables.raw("label_section"))
    val overrides = dataDir.resolve("reference").resolve(Overrides.FileName)
    Files.createDirectories(overrides.getParent)
    Files.write(overrides, "rawName,rxcui,note\n".getBytes(UTF_8))
    ()
  }

  private lazy val built: (Array[LabelVersion], Array[Reject]) = {
    seeded
    val (rows, rejects) = LabelVersions.build(sections, formulary.map(_.rxcui).toSet, "run-1")
    (rows.collect(), rejects.collect())
  }

  private def rows(setId: String): Array[LabelVersion] = built._1.filter(_.setId == setId).sortBy(_.version)

  behavior of "LabelVersions"

  it should "give one row per setId and version" in {
    rows("set-brand").map(_.version).toSeq shouldBe Seq(1, 2, 3)
    built._1.map(r => (r.setId, r.version)).distinct should have length built._1.length.toLong
    built._1 should have length 8
  }

  it should "parse the effective date" in {
    rows("set-brand").last.effectiveDate shouldBe Date.valueOf("2020-01-05")
  }

  it should "flag every version of the reference setId" in {
    rows("set-brand").map(_.isReference).toSeq shouldBe Seq(true, true, true)
    rows("set-generic").map(_.isReference).toSeq shouldBe Seq(false)
  }

  it should "choose exactly one reference setId per ingredient" in {
    val refs =
      built._1.filter(_.isReference).groupBy(_.rxcui).view.mapValues(_.map(_.setId).distinct.toSeq).toMap
    refs shouldBe Map(metformin -> Seq("set-brand"), canagliflozin -> Seq("set-cana-new"))
  }

  it should "choose a systemic label over a newer local one, and a local one when there is nothing else" in {
    seeded
    val routed = spark.read
      .schema(Encoders.product[LabelSection].schema)
      .json(resource("S4/label_section_route.jsonl"))
      .as[LabelSection]
    val (rows, _) = LabelVersions.build(routed, formulary.map(_.rxcui).toSet, "run-1")
    rows.collect().filter(_.isReference).map(r => r.rxcui -> r.setId).toMap shouldBe Map(
      canagliflozin -> "route-brand-tablet",
      sitagliptin -> "route-only-eye"
    )
  }

  it should "reject an unresolved label, not drop it" in {
    rows("set-unknown") shouldBe empty
    built._2.filter(_.raw == "set-unknown:1").map(_.reason).toSeq shouldBe Seq(LabelVersions.Unresolved)
  }

  it should "reject a bad effective date" in {
    rows("set-baddate") shouldBe empty
    built._2.filter(_.raw == "set-baddate:1").map(_.reason).toSeq shouldBe Seq(LabelVersions.BadDate)
    built._2.foreach { r =>
      r.source shouldBe "labels"
      r.file shouldBe "raw.label_section"
      r.line shouldBe 0L
    }
  }

  it should "mark a two-ingredient label as not single-ingredient and not the reference" in {
    val combo = rows("set-combo").head
    combo.isSingleIngredient shouldBe false
    combo.isReference shouldBe false
    combo.rxcui shouldBe canagliflozin
  }

  it should "not treat a label with an unresolved second ingredient as single-ingredient" in {
    val m = VersionMeta("s", 1, "20240101", Seq("CANAGLIFLOZIN", "XYZZY"), false, "34084-4")
    val found = VersionIngredients("s", 1, Seq(canagliflozin), allResolved = false)
    LabelVersions.check(m, found, Set.empty, "r").row.map(_.isSingleIngredient) shouldBe Some(false)
  }

  behavior of "LabelVersionStage"

  it should "write clean.label_version, the rejects and the missing list" in {
    seeded
    val stage = StageRunner.load("clean.label_version")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Daily, Cadence.Full))
    stage.map(_.run(testContext())) shouldBe Right(StageResult(10L, 8L, 2L))
    val table = Delta.read[LabelVersion](LabelVersionStage.path)
    table.count() shouldBe 8L
    table.select("setId", "version").distinct().count() shouldBe 8L
    LabelVersionStage.missing(formulary.toDS(), table) shouldBe Seq(s"sitagliptin ($sitagliptin)")
  }

  behavior of "LabelVersions.drugIngredients"

  it should "leave out the alcohol pads and diluents of a kit" in {
    LabelVersions.drugIngredients(Seq("ADALIMUMAB", "ISOPROPYL ALCOHOL")) shouldBe Seq("ADALIMUMAB")
    LabelVersions.drugIngredients(Seq("Insulin lispro", "water")) shouldBe Seq("Insulin lispro")
    LabelVersions.drugIngredients(Seq("MEROPENEM", "SODIUM CHLORIDE")) shouldBe Seq("MEROPENEM")
    LabelVersions.drugIngredients(Seq("ETANERCEPT", "BENZYL ALCOHOL")) shouldBe Seq("ETANERCEPT")
  }

  it should "keep a real combination and a label of a kit part alone" in {
    LabelVersions.drugIngredients(Seq("SITAGLIPTIN PHOSPHATE", "METFORMIN HYDROCHLORIDE")) shouldBe
      Seq("SITAGLIPTIN PHOSPHATE", "METFORMIN HYDROCHLORIDE")
    LabelVersions.drugIngredients(Seq("SODIUM CHLORIDE")) shouldBe Seq("SODIUM CHLORIDE")
    LabelVersions.drugIngredients(Seq.empty) shouldBe empty
  }
}
