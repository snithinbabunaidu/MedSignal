package medsignal.identity

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import medsignal.common.{Cadence, Delta, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.raw.faers.FaersDrug
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.rxnorm.{RxNormIngredientMap, RxNormName}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class DrugIdentitySpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val metformin = "6809"
  private val canagliflozin = "1373458"
  private val sitagliptin = "593411"
  private val gemifloxacin = "138099"

  private val names = Seq(
    RxNormName(metformin, "IN", "metformin", "RXNORM"),
    RxNormName("235743", "PIN", "metformin hydrochloride", "RXNORM"),
    RxNormName("151827", "BN", "Glucophage", "RXNORM"),
    RxNormName(canagliflozin, "IN", "canagliflozin", "RXNORM"),
    RxNormName("1373464", "BN", "Invokana", "RXNORM"),
    RxNormName("1545149", "MIN", "canagliflozin / metformin", "RXNORM"),
    RxNormName("1545156", "BN", "Invokamet", "RXNORM"),
    RxNormName(sitagliptin, "IN", "sitagliptin", "RXNORM"),
    RxNormName("999001", "BPCK", "Starter Pack", "RXNORM"), // a pack: no row in the map
    RxNormName("900001", "BN", "Duoname", "RXNORM"), // one name, two concepts, different ingredients
    RxNormName("900002", "BN", "Duoname", "RXNORM")
  )

  private val ingredientMap = Seq(
    RxNormIngredientMap(metformin, metformin, "IN"),
    RxNormIngredientMap("235743", metformin, "PIN"),
    RxNormIngredientMap("151827", metformin, "BN"),
    RxNormIngredientMap(canagliflozin, canagliflozin, "IN"),
    RxNormIngredientMap("1373464", canagliflozin, "BN"),
    RxNormIngredientMap("1545149", canagliflozin, "MIN"),
    RxNormIngredientMap("1545149", metformin, "MIN"),
    RxNormIngredientMap("1545156", canagliflozin, "BN"),
    RxNormIngredientMap("1545156", metformin, "BN"),
    RxNormIngredientMap(sitagliptin, sitagliptin, "IN"),
    RxNormIngredientMap("900001", metformin, "BN"),
    RxNormIngredientMap("900002", sitagliptin, "BN")
  )

  private val formulary = Seq(
    FormularyDrug(canagliflozin, "canagliflozin", "SGLT2 inhibitor", "test"),
    FormularyDrug(sitagliptin, "sitagliptin", "DPP-4 inhibitor", "test"),
    FormularyDrug(gemifloxacin, "gemifloxacin", "Fluoroquinolone", "not in the RxNorm release")
  )

  private def drug(id: Long, name: String, prodAi: Option[String] = None): FaersDrug =
    FaersDrug(id, id, 1, "PS", name, prodAi, "2024Q1")

  private val firstDrugs = Seq(
    drug(1, "INVOKANA", Some("CANAGLIFLOZIN")),
    drug(2, "Invokana ", Some("CANAGLIFLOZIN")), // the same key as the row above
    drug(3, "INVOKANA"),
    drug(4, "METFORMIN HCL 500 MG TABLETS"),
    drug(5, "metformin"),
    drug(6, "INVOKAMET", Some("CANAGLIFLOZIN\\METFORMIN HYDROCHLORIDE")),
    drug(7, "XYZZY"),
    drug(8, "GEMIFLOXACIN"),
    drug(9, "DUONAME"),
    drug(10, "JANUVIA")
  )

  private val firstTable = Set(
    DrugXref("INVOKANA", Some(canagliflozin), "prod_ai", 0.95),
    DrugXref("METFORMIN HCL 500 MG TABLETS", Some(metformin), "stripped", 0.70),
    DrugXref("METFORMIN", Some(metformin), "exact", 0.90),
    DrugXref("INVOKAMET", Some(canagliflozin), "prod_ai", 0.95),
    DrugXref("INVOKAMET", Some(metformin), "prod_ai", 0.95),
    DrugXref("XYZZY", None, "none", 0.0),
    DrugXref("GEMIFLOXACIN", Some(gemifloxacin), "exact", 0.90),
    DrugXref("DUONAME", None, "none", 0.0),
    DrugXref("JANUVIA", None, "none", 0.0)
  )

  private val januviaDose = DrugXref("JANUVIA 100MG", Some(sitagliptin), "prod_ai", 0.95)

  private val header = "rawName,rxcui,note"

  private def overridesFile: Path = dataDir.resolve("reference").resolve(Overrides.FileName)

  private def writeOverrides(rows: String*): Unit = {
    Files.createDirectories(overridesFile.getParent)
    Files.write(overridesFile, (header +: rows).mkString("", "\n", "\n").getBytes(UTF_8))
    ()
  }

  private def table: Array[DrugXref] = Delta.read[DrugXref](DrugIdentity.path).collect()

  private def rowsOf(rawName: String): Set[DrugXref] = table.filter(_.rawName == rawName).toSet

  private def runStage(): StageResult = new DrugXrefStage().run(testContext(Cadence.Quarterly))

  /** The first run of the suite, on the first drug rows and an override file with a header only. */
  private lazy val first: StageResult = {
    Delta.overwrite(names.toDS(), Tables.raw("rxnorm_names"))
    Delta.overwrite(ingredientMap.toDS(), Tables.raw("rxnorm_ingredient_map"))
    Delta.overwrite(formulary.toDS(), Tables.raw("formulary"))
    Delta.overwrite(firstDrugs.toDS(), Tables.raw("faers_drug"), Seq("quarter"))
    writeOverrides()
    runStage()
  }

  behavior of "DrugXrefStage"

  it should "resolve each distinct FAERS string once, by the first method that succeeds" in {
    first shouldBe StageResult(8L, 9L, 0L)
    table.toSet shouldBe firstTable
    table should have length 9
  }

  it should "resolve a formulary ingredient that the RxNorm release does not hold" in {
    first.rowsOut shouldBe 9L
    rowsOf("GEMIFLOXACIN") shouldBe Set(DrugXref("GEMIFLOXACIN", Some(gemifloxacin), "exact", 0.90))
  }

  it should "be idempotent on re-run" in {
    first.rowsOut shouldBe 9L
    runStage() shouldBe StageResult(0L, 0L, 0L)
    table.toSet shouldBe firstTable
    table should have length 9
  }

  it should "append rows for new strings only" in {
    first.rowsOut shouldBe 9L
    Delta.append(
      Seq(
        drug(11, "Januvia 100mg", Some("SITAGLIPTIN PHOSPHATE")),
        drug(12, "INVOKANA", Some("SOMETHING ELSE"))
      ).toDS(),
      Tables.raw("faers_drug"),
      Seq("quarter")
    )
    runStage() shouldBe StageResult(1L, 1L, 0L)
    table.toSet shouldBe firstTable + januviaDose
    table should have length 10
  }

  it should "be registered as identity.drug_xref for the quarterly and full cadences" in {
    val stage = StageRunner.load("identity.drug_xref")
    stage.map(_.name) shouldBe Right("identity.drug_xref")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Quarterly, Cadence.Full))
  }

  behavior of "DrugIdentity"

  it should "fill a previously unmatched string after the index gains the name, and leave resolved rows unchanged" in {
    first.rowsOut shouldBe 9L
    Delta.append(Seq(RxNormName("621590", "BN", "Januvia", "RXNORM")).toDS(), Tables.raw("rxnorm_names"))
    Delta.append(
      Seq(RxNormIngredientMap("621590", sitagliptin, "BN")).toDS(),
      Tables.raw("rxnorm_ingredient_map")
    )
    DrugIdentity.reresolveUnmatched() shouldBe 1L
    val januvia = DrugXref("JANUVIA", Some(sitagliptin), "exact", 0.90)
    table.toSet shouldBe firstTable - DrugXref("JANUVIA", None, "none", 0.0) + januvia + januviaDose
    table should have length 10
    DrugIdentity.reresolveUnmatched() shouldBe 0L
    table should have length 10
  }

  it should "re-resolve a string when an override is added for it, and change nothing on the next run" in {
    first.rowsOut shouldBe 9L
    writeOverrides("metformin,593411,a test override", "XYZZY,6809,", "xyzzy,1373458,")
    runStage() shouldBe StageResult(0L, 3L, 0L)
    rowsOf("METFORMIN") shouldBe Set(DrugXref("METFORMIN", Some(sitagliptin), "override", 1.0))
    rowsOf("XYZZY") shouldBe Set(
      DrugXref("XYZZY", Some(metformin), "override", 1.0),
      DrugXref("XYZZY", Some(canagliflozin), "override", 1.0)
    )
    rowsOf("INVOKANA") shouldBe Set(DrugXref("INVOKANA", Some(canagliflozin), "prod_ai", 0.95))
    table should have length 11
    val before = table.toSet
    runStage() shouldBe StageResult(0L, 0L, 0L)
    DrugIdentity.applyOverrides() shouldBe 0L
    table.toSet shouldBe before
  }

  it should "resolve label and recall names through ensureResolved, appending only the new ones" in {
    first.rowsOut shouldBe 9L
    val asked = Seq("Glucophage", "glucophage ", "Unknown Thing", "metformin").toDS()
    DrugIdentity.ensureResolved(asked).collect().toSet shouldBe Set(
      DrugXref("GLUCOPHAGE", Some(metformin), "exact", 0.90),
      DrugXref("UNKNOWN THING", None, "none", 0.0),
      DrugXref("METFORMIN", Some(sitagliptin), "override", 1.0)
    )
    table should have length 13
    DrugIdentity.ensureResolved(asked).count() shouldBe 3L
    table should have length 13
  }

  it should "apply an override to a string that arrives after the override was written" in {
    first.rowsOut shouldBe 9L
    writeOverrides("metformin,593411,a test override", "XYZZY,6809,", "xyzzy,1373458,", "Newbrand,1373458,")
    runStage() shouldBe StageResult(0L, 0L, 0L)
    rowsOf("NEWBRAND") shouldBe empty
    DrugIdentity.ensureResolved(Seq("newbrand").toDS()).collect() shouldBe
      Array(DrugXref("NEWBRAND", Some(canagliflozin), "override", 1.0))
  }

  it should "keep (rawName, rxcui) unique" in {
    first.rowsOut shouldBe 9L
    val rows = table
    rows.map(x => (x.rawName, x.rxcui)).distinct should have length rows.length.toLong
    rows.map(_.rawName).foreach(name => name shouldBe DrugNames.key(name))
  }

  it should "stop the run when the override file has a line it cannot read" in {
    first.rowsOut shouldBe 9L
    val good = Files.readAllBytes(overridesFile)
    writeOverrides("BAD,,")
    try {
      val failure = intercept[IllegalStateException](runStage())
      failure.getMessage should startWith("identity.drug_xref: ")
      failure.getMessage should endWith("drug_overrides.csv: line 2: missing rxcui")
    } finally {
      Files.write(overridesFile, good)
      ()
    }
  }

  it should "build the FAERS key from the name, or from prod_ai when the name is empty" in {
    DrugIdentity.faersKey("  invokana  100mg ", Some("X")) shouldBe "INVOKANA 100MG"
    DrugIdentity.faersKey(" ", Some("canagliflozin")) shouldBe "CANAGLIFLOZIN"
    DrugIdentity.faersKey("", None) shouldBe ""
  }

  behavior of "DrugXrefStage.faersCandidates"

  it should "give one candidate per unknown name with its most frequent prod_ai, the first alphabetically on a tie" in {
    first.rowsOut shouldBe 9L
    val rows = Seq(
      drug(1, "ZED", Some("B")),
      drug(2, "ZED", Some("B")),
      drug(3, "zed", Some("A")),
      drug(4, "ZED ", Some("A")),
      drug(5, "ZED"),
      drug(6, "ZED"),
      drug(7, "ZED"),
      drug(8, "YOT", Some("RARE")),
      drug(9, "YOT", Some("COMMON")),
      drug(10, "YOT", Some("COMMON")),
      drug(11, "WUB"),
      drug(12, "INVOKANA", Some("CANAGLIFLOZIN")) // already in the table
    ).toDS()
    DrugXrefStage.faersCandidates(rows).collect().toSet shouldBe Set(
      NameCandidate("ZED", Some("A")),
      NameCandidate("YOT", Some("COMMON")),
      NameCandidate("WUB", None)
    )
  }

  behavior of "NameIndex.build"

  it should "index every name of a concept that leads to an ingredient, and leave out an ambiguous name" in {
    val built = NameIndex.buildCounted(names.toDS(), ingredientMap.toDS())
    built.ambiguous shouldBe 1L
    built.index.lookup("METFORMIN") shouldBe Some(Seq(metformin))
    built.index.lookup("METFORMIN HYDROCHLORIDE") shouldBe Some(Seq(metformin))
    built.index.lookup("INVOKANA") shouldBe Some(Seq(canagliflozin))
    built.index.lookup("CANAGLIFLOZIN METFORMIN") shouldBe Some(Seq(canagliflozin, metformin))
    built.index.lookup("INVOKAMET") shouldBe Some(Seq(canagliflozin, metformin))
    built.index.lookup("STARTER PACK") shouldBe None
    built.index.lookup("DUONAME") shouldBe None
    built.index.size shouldBe 8
    NameIndex.build(names.toDS(), ingredientMap.toDS()).lookup("GLUCOPHAGE") shouldBe Some(Seq(metformin))
  }

  behavior of "IdentityReport"

  it should "measure the share of drug rows that resolve, over all rows and over formulary mentions" in {
    val drugs = Seq(
      drug(1, "INVOKANA", Some("CANAGLIFLOZIN")),
      drug(2, "INVOKANA", Some("CANAGLIFLOZIN")),
      drug(3, "Invokana", Some("CANAGLIFLOZIN")),
      drug(4, "CANAGLIFLOZIN 100MG"),
      drug(5, "ASPIRIN"),
      drug(6, "ASPIRIN"),
      drug(7, "XYZZY"),
      drug(8, "XYZZY"),
      drug(9, "XYZZY"),
      drug(10, "XYZZY")
    ).toDS()
    val xref = Seq(
      DrugXref("INVOKANA", Some(canagliflozin), "prod_ai", 0.95),
      DrugXref("ASPIRIN", Some("1191"), "exact", 0.90),
      DrugXref("CANAGLIFLOZIN 100MG", None, "none", 0.0),
      DrugXref("XYZZY", None, "none", 0.0)
    ).toDS()
    val mentioned = IdentityReport.mentions(drugs, xref)
    IdentityReport.overall(mentioned) shouldBe ResolutionRate(5L, 10L)
    IdentityReport.overall(mentioned).rate shouldBe 0.5
    // formulary mentions: the three INVOKANA rows (by prod_ai) and CANAGLIFLOZIN 100MG (by name)
    IdentityReport.formulary(mentioned, formulary.toDS()) shouldBe ResolutionRate(3L, 4L)
    IdentityReport.topUnmatched(mentioned) shouldBe
      Seq(UnmatchedName("XYZZY", 4L), UnmatchedName("CANAGLIFLOZIN 100MG", 1L))
    IdentityReport.topUnmatched(mentioned, limit = 1) shouldBe Seq(UnmatchedName("XYZZY", 4L))
    IdentityReport.byMethod(xref) shouldBe Seq(
      MethodCount("override", 0L, 0L),
      MethodCount("prod_ai", 1L, 1L),
      MethodCount("exact", 1L, 1L),
      MethodCount("stripped", 0L, 0L),
      MethodCount("none", 2L, 2L)
    )
  }

  it should "find an ingredient name only as whole words" in {
    IdentityReport.containsWholeWords("CANAGLIFLOZIN 100MG", "CANAGLIFLOZIN") shouldBe true
    IdentityReport.containsWholeWords("XCANAGLIFLOZIN", "CANAGLIFLOZIN") shouldBe false
    IdentityReport.containsWholeWords("HUMALOG INSULIN LISPRO KWIKPEN", "INSULIN LISPRO") shouldBe true
    IdentityReport.containsWholeWords("INSULIN GLARGINE", "INSULIN LISPRO") shouldBe false
    val isMention = IdentityReport.isFormularyMention(Seq("CANAGLIFLOZIN", "SITAGLIPTIN")) _
    isMention("Januvia", Some("SITAGLIPTIN PHOSPHATE")) shouldBe true
    isMention("canagliflozin-metformin", None) shouldBe true
    isMention("JANUVIA", None) shouldBe false
    ResolutionRate(0L, 0L).rate shouldBe 0.0
  }
}
