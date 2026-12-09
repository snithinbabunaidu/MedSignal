package medsignal.advanced.exposure

import com.typesafe.config.ConfigFactory
import medsignal.common.{Cadence, Delta, StageResult, Tables}
import medsignal.identity.{DrugIdentity, DrugXref}
import medsignal.raw.rxnorm.{RxNormIngredientMap, RxNormName}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ExposureStageSpec extends AnyFlatSpec with should.Matchers with ExposureFixture {

  import ExposureFixture._
  import spark.implicits._

  private val EnabledKey = "medsignal.evaluation.enabled"

  private val names = Seq(
    RxNormName(Metformin, "IN", "metformin", "RXNORM"),
    RxNormName("235743", "PIN", "metformin hydrochloride", "RXNORM"),
    RxNormName(Canagliflozin, "IN", "canagliflozin", "RXNORM"),
    RxNormName(Sitagliptin, "IN", "sitagliptin", "RXNORM"),
    RxNormName("621590", "PIN", "sitagliptin phosphate", "RXNORM")
  )

  private val ingredientMap = Seq(
    RxNormIngredientMap(Metformin, Metformin, "IN"),
    RxNormIngredientMap("235743", Metformin, "PIN"),
    RxNormIngredientMap(Canagliflozin, Canagliflozin, "IN"),
    RxNormIngredientMap(Sitagliptin, Sitagliptin, "IN"),
    RxNormIngredientMap("621590", Sitagliptin, "PIN")
  )

  /** The input tables, written once. `clean.drug_xref` does not exist before the first run. */
  private lazy val inputs: Unit = {
    Delta.overwrite(partd, Tables.raw("partd_drug"))
    Delta.overwrite(names.toDS(), Tables.raw("rxnorm_names"))
    Delta.overwrite(ingredientMap.toDS(), Tables.raw("rxnorm_ingredient_map"))
    Delta.overwrite(cases, Tables.clean("case"))
    Delta.overwrite(caseDrug, Tables.clean("case_drug"))
    Delta.overwrite(caseReaction, Tables.clean("case_reaction"))
    Delta.overwrite(signalPairs.map(signal _), Tables.results("Signal"))
  }

  private def run(cadence: Cadence = Cadence.Full): StageResult = {
    inputs
    new ExposureStage().run(testContext(cadence))
  }

  private def enabled[A](body: => A): A = {
    System.setProperty(EnabledKey, "true")
    ConfigFactory.invalidateCaches()
    try body
    finally {
      System.clearProperty(EnabledKey)
      ConfigFactory.invalidateCaches()
    }
  }

  private def exposure: Seq[Exposure] = Delta.read[Exposure](ExposureStage.ExposurePath).collect().toSeq

  private def signalExposure: Seq[SignalExposure] =
    Delta.read[SignalExposure](ExposureStage.SignalExposurePath).collect().toSeq

  private def xrefRows: Seq[DrugXref] = Delta.read[DrugXref](DrugIdentity.path).collect().toSeq

  // through the identity step metformin has 255,000 claims in 2023: two brand lines and the combination
  private val expectedExposure = Set(
    Exposure(Metformin, 2023, 255000L, Some(5 * 100000.0 / 255000L)),
    Exposure(Metformin, 2024, 300000L, Some(1 * 100000.0 / 300000L)),
    Exposure(Canagliflozin, 2023, 45000L, Some(2 * 100000.0 / 45000L)),
    Exposure(Sitagliptin, 2024, 900L, None)
  )

  private val expectedSignalExposure = Set(
    SignalExposure(Metformin, "LACTIC ACIDOSIS", 2023, Some(3 * 100000.0 / 255000L)),
    SignalExposure(Metformin, "LACTIC ACIDOSIS", 2024, Some(1 * 100000.0 / 300000L)),
    SignalExposure(Canagliflozin, "KETOACIDOSIS", 2023, Some(1 * 100000.0 / 45000L)),
    SignalExposure(Sitagliptin, "PANCREATITIS", 2024, None)
  )

  behavior of "ExposureStage"

  it should "do nothing unless the evaluation switch is on" in {
    run() shouldBe StageResult(0L, 0L, 0L)
    Delta.exists(ExposureStage.ExposurePath) shouldBe false
    Delta.exists(ExposureStage.SignalExposurePath) shouldBe false
    Delta.exists(DrugIdentity.path) shouldBe false
  }

  it should "write both tables with unique keys" in {
    // seven Part D rows in; four rows in each table out; one generic name that did not resolve
    enabled(run()) shouldBe StageResult(rowsIn = 7L, rowsOut = 8L, rowsRejected = 1L)

    exposure.toSet shouldBe expectedExposure
    exposure.map(e => (e.rxcui, e.year)).distinct should have length exposure.length.toLong
    signalExposure.toSet shouldBe expectedSignalExposure
    signalExposure
      .map(s => (s.rxcui, s.term, s.year))
      .distinct should have length signalExposure.length.toLong
  }

  it should "give the same rows on a re-run" in {
    val first = enabled(run())
    val names = xrefRows
    enabled(run(Cadence.Quarterly)) shouldBe first

    exposure.toSet shouldBe expectedExposure
    exposure should have length 4
    signalExposure.toSet shouldBe expectedSignalExposure
    signalExposure should have length 4
    // the five generic names were appended to drug_xref once: the combination has two rows
    xrefRows.toSet shouldBe names.toSet
    xrefRows should have length 6
    xrefRows.filter(_.rxcui.isEmpty).map(_.rawName) shouldBe Seq("ZZYZX COMPOUND")
  }

  it should "run on the quarterly and full cadences under its contract name" in {
    val stage = new ExposureStage()
    stage.name shouldBe "advanced.exposure"
    stage.cadences shouldBe Set(Cadence.Quarterly, Cadence.Full)
  }

  it should "read its minimum from medsignal.exposure.minClaims" in {
    ExposureStage.minClaims shouldBe 1000L
  }
}
