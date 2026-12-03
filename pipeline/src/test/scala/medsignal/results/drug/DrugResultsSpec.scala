package medsignal.results.drug

import medsignal.common.{
  Cadence,
  Delta,
  Reject,
  RunContext,
  SparkTestSession,
  StageResult,
  StageRunner,
  Tables
}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.rxnorm.{RxClassMember, RxNormName}
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class DrugResultsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val names = Seq(
    RxNormName("1373458", "IN", "canagliflozin", "RXNORM"),
    RxNormName("2551", "IN", "ciprofloxacin", "RXNORM"),
    RxNormName("6809", "IN", "metformin", "RXNORM"),
    // a second ingredient name for the same concept must not make a second row
    RxNormName("6809", "IN", "a second name for metformin", "RXNORM"),
    RxNormName("44", "IN", "mesna", "RXNORM"),
    // not ingredients: a brand, a salt, a product, and an ingredient name from another source
    RxNormName("1373464", "BN", "Invokana", "RXNORM"),
    RxNormName("1546031", "PIN", "canagliflozin anhydrous", "RXNORM"),
    RxNormName("1373463", "SCD", "canagliflozin 100 MG Oral Tablet", "RXNORM"),
    RxNormName("1373458", "SU", "CANAGLIFLOZIN", "MTHSPL")
  )

  private val formulary = Seq(
    FormularyDrug("1373458", "canagliflozin", "SGLT2 inhibitor", "Test row one"),
    FormularyDrug("2551", "ciprofloxacin", "Fluoroquinolone", "Test row two"),
    // really so: the prescribable subset of RxNorm has no row at all for gemifloxacin
    FormularyDrug("138099", "gemifloxacin", "Fluoroquinolone", "Not in the release"),
    FormularyDrug("1373464", "invokana", "SGLT2 inhibitor", "A brand, not an ingredient")
  )

  private val classes = Seq(
    RxClassMember("1373458", "A10BK", "Sodium-glucose co-transporter 2 (SGLT2) inhibitors"),
    RxClassMember("6809", "A10BA", "Biguanides"),
    RxClassMember("6809", "A10BD", "Antidiabetic combinations")
  )

  private def table: Seq[Drug] = Delta.read[Drug](Tables.results("Drug")).collect().toSeq.sortBy(_.rxcui)

  /** The inputs above are written and the stage runs once; most tests read this copy of the table. */
  private lazy val firstRun: RunContext = testContext()
  private lazy val (firstResult, firstTable) = {
    Delta.overwrite(names.toDS(), Tables.raw("rxnorm_names"))
    Delta.overwrite(formulary.toDS(), Tables.raw("formulary"))
    Delta.overwrite(classes.toDS(), Tables.raw("rxclass"))
    val result = new DrugResultsStage().run(firstRun)
    (result, table)
  }

  private def drug(rxcui: String): Option[Drug] = firstTable.find(_.rxcui == rxcui)

  behavior of "DrugResultsStage"

  it should "do nothing when raw.rxnorm_names has no ingredients" in {
    new DrugResultsStage().run(testContext()) shouldBe StageResult(0L, 0L, 0L)
    Delta.exists(Tables.results("Drug")) shouldBe false
  }

  it should "give a formulary ingredient onFormulary = true and the formulary class" in {
    // four ingredients, one formulary drug the release does not hold, one formulary row that is a brand
    firstResult shouldBe StageResult(rowsIn = 6L, rowsOut = 5L, rowsRejected = 1L)
    drug("1373458") shouldBe Some(
      Drug("1373458", "canagliflozin", Some("SGLT2 inhibitor"), onFormulary = true)
    )
    drug("2551") shouldBe Some(Drug("2551", "ciprofloxacin", Some("Fluoroquinolone"), onFormulary = true))
  }

  it should "give a non-formulary ingredient onFormulary = false" in {
    drug("6809").map(_.onFormulary) shouldBe Some(false)
    drug("44").map(_.onFormulary) shouldBe Some(false)
  }

  it should "give a non-formulary ingredient its alphabetically first RxClass name" in {
    drug("6809").flatMap(_.drugClass) shouldBe Some("Antidiabetic combinations")
  }

  it should "leave the class empty when neither the formulary nor RxClass has one" in {
    drug("44") shouldBe Some(Drug("44", "mesna", None, onFormulary = false))
  }

  it should "keep a formulary drug that the release does not hold, under the formulary's name" in {
    drug("138099") shouldBe Some(Drug("138099", "gemifloxacin", Some("Fluoroquinolone"), onFormulary = true))
  }

  it should "write one row per ingredient concept, unique on rxcui" in {
    firstTable.map(_.rxcui) shouldBe Seq("1373458", "138099", "2551", "44", "6809")
    drug("6809").map(_.name) shouldBe Some("a second name for metformin")
  }

  it should "reject a formulary rxcui that RxNorm knows as something other than an ingredient" in {
    firstTable.map(_.rxcui) should not contain "1373464"
    val runId = firstRun.runId // a local value: the filter must not capture the spec
    val rejects = Delta.read[Reject](Tables.ops("rejects")).filter(_.runId == runId).collect().toSeq
    rejects.map(r => (r.source, r.file, r.line, r.raw, r.reason)) shouldBe Seq(
      ("drug", "raw.formulary", 0L, "1373464,invokana", "formulary rxcui is not an RxNorm ingredient")
    )
  }

  it should "have the schema of Drug" in {
    firstTable should not be empty
    val written = spark.read.format("delta").load(Tables.results("Drug")).schema
    written
      .map(f => f.name -> f.dataType) shouldBe Encoders.product[Drug].schema.map(f => f.name -> f.dataType)
  }

  it should "be registered under the name results.drug and replace the table on every run" in {
    firstTable should have length 5
    val stage = StageRunner.load("results.drug")
    stage.map(_.name) shouldBe Right("results.drug")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Quarterly, Cadence.Full))

    // metformin leaves RxNorm: the next run must drop its row
    Delta.overwrite(names.filterNot(_.rxcui == "6809").toDS(), Tables.raw("rxnorm_names"))
    stage.map(StageRunner.run(_, testContext())) shouldBe Right(StageResult(5L, 4L, 1L))
    table.map(_.rxcui) shouldBe Seq("1373458", "138099", "2551", "44")
  }

  behavior of "DrugResults.drugClass"

  it should "prefer the formulary class" in {
    DrugResults.drugClass(Some("SGLT2 inhibitor"), Seq("Biguanides")) shouldBe Some("SGLT2 inhibitor")
  }

  it should "take the alphabetically first RxClass name otherwise" in {
    DrugResults.drugClass(None, Seq("Biguanides", "Antidiabetic combinations")) shouldBe
      Some("Antidiabetic combinations")
  }

  it should "be empty with neither" in {
    DrugResults.drugClass(None, Nil) shouldBe None
  }
}
