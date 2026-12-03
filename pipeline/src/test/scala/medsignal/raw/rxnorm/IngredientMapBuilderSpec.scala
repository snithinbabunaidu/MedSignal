package medsignal.raw.rxnorm

import java.nio.file.Paths

import com.typesafe.config.ConfigFactory
import medsignal.common.{Delta, Reject, RunContext, SparkTestSession, StageResult, Tables}
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class IngredientMapBuilderSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  // the concepts in the fixture files, all real
  private val Canagliflozin = "1373458" // IN
  private val Metformin = "6809" // IN
  private val Invokana = "1373464" // BN
  private val Invokamet = "1545151" // BN of the two-ingredient product
  private val CanagliflozinAnhydrous = "1546031" // PIN
  private val CanagliflozinMetformin = "1545149" // MIN
  private val Canagliflozin100 = "1373459" // SCDC
  private val Canagliflozin100Tablet = "1373463" // SCD
  private val Invokana100Tablet = "1373469" // SBD
  private val CanagliflozinMetforminTablet = "1545164" // SCD with two ingredients
  private val OralTablet = "317541" // DF, leads to no ingredient

  /** The folder that holds the two fixture files. */
  private def fixtureDir: String = Paths.get(resource("I3/RXNCONSO.RRF")).getParent.toString

  /** Builds the map from the fixture files; the names must be loaded. */
  private def build(ctx: RunContext = testContext()): StageResult =
    IngredientMapBuilder.build(fixtureDir, ctx)

  private def table: Seq[RxNormIngredientMap] =
    Delta.read[RxNormIngredientMap](Tables.raw("rxnorm_ingredient_map")).collect().toSeq

  /** The names are loaded and the map is built once; most tests read this copy of the table. */
  private lazy val firstRun: RunContext = testContext()
  private lazy val (firstResult, firstTable) = {
    RxNormNamesLoader.load(fixtureDir, firstRun)
    val result = build(firstRun)
    (result, table)
  }

  private def ingredientsOf(rxcui: String, rows: Seq[RxNormIngredientMap] = firstTable): Seq[String] =
    rows.filter(_.rxcui == rxcui).map(_.ingredientRxcui).sorted

  private def withMaxHops[A](hops: Int)(body: => A): A = {
    System.setProperty("medsignal.rxnorm.maxIngredientHops", hops.toString)
    ConfigFactory.invalidateCaches()
    try body
    finally {
      System.clearProperty("medsignal.rxnorm.maxIngredientHops")
      ConfigFactory.invalidateCaches()
    }
  }

  behavior of "IngredientMapBuilder"

  it should "map a brand name to its ingredient" in {
    firstResult shouldBe StageResult(rowsIn = 21L, rowsOut = 15L, rowsRejected = 1L)
    ingredientsOf(Invokana) shouldBe Seq(Canagliflozin)
  }

  it should "map a salt (PIN) to its ingredient" in {
    ingredientsOf(CanagliflozinAnhydrous) shouldBe Seq(Canagliflozin)
  }

  it should "map a single-ingredient product through its component" in {
    ingredientsOf(Canagliflozin100) shouldBe Seq(Canagliflozin)
    ingredientsOf(Canagliflozin100Tablet) shouldBe Seq(Canagliflozin)
  }

  it should "map a branded product to its ingredient" in {
    ingredientsOf(Invokana100Tablet) shouldBe Seq(Canagliflozin)
  }

  it should "yield two rows for a two-ingredient product" in {
    ingredientsOf(CanagliflozinMetforminTablet) shouldBe Seq(Canagliflozin, Metformin)
    ingredientsOf(CanagliflozinMetformin) shouldBe Seq(Canagliflozin, Metformin)
    ingredientsOf(Invokamet) shouldBe Seq(Canagliflozin, Metformin)
  }

  it should "map an ingredient to itself and to nothing else" in {
    ingredientsOf(Canagliflozin) shouldBe Seq(Canagliflozin)
    ingredientsOf(Metformin) shouldBe Seq(Metformin)
  }

  it should "only ever map to an ingredient concept" in {
    firstTable.map(_.ingredientRxcui).toSet shouldBe Set(Canagliflozin, Metformin)
  }

  it should "leave out a concept with no path to an ingredient" in {
    ingredientsOf(OralTablet) shouldBe empty
  }

  it should "give tty as the term type of the mapped concept" in {
    firstTable.map(row => row.rxcui -> row.tty).toMap shouldBe Map(
      Canagliflozin -> "IN",
      Metformin -> "IN",
      Invokana -> "BN",
      Invokamet -> "BN",
      CanagliflozinAnhydrous -> "PIN",
      CanagliflozinMetformin -> "MIN", // it also has a TMSY name
      Canagliflozin100 -> "SCDC",
      "1545160" -> "SCDC",
      "860974" -> "SCDC",
      Canagliflozin100Tablet -> "SCD", // it also has SY and PSN names
      CanagliflozinMetforminTablet -> "SCD",
      Invokana100Tablet -> "SBD" // it also has SY and PSN names, and a name from another source
    )
  }

  it should "write each concept and ingredient once, also when built again" in {
    firstTable should have length 15
    firstTable.distinct should have length 15
    build()
    table.toSet shouldBe firstTable.toSet
    table should have length 15
  }

  it should "make a short RXNREL line one reject" in {
    firstResult.rowsRejected shouldBe 1L
    val runId = firstRun.runId // a local value: the filter must not capture the spec
    val rejects = Delta
      .read[Reject](Tables.ops("rejects"))
      .filter(r => r.runId == runId && r.file == "RXNREL.RRF")
      .collect()
    rejects.map(r => (r.source, r.line, r.raw, r.reason)) shouldBe Array(
      ("rxnorm", 6L, "1373458||CUI|RO|1373459|", "expected 16 fields, found 5")
    )
  }

  it should "follow at most maxIngredientHops steps" in {
    // one step reaches brands, salts and components; a product is two steps away
    firstTable should not be empty
    withMaxHops(1) {
      build()
      val oneStep = table
      ingredientsOf(Invokana, oneStep) shouldBe Seq(Canagliflozin)
      ingredientsOf(Canagliflozin100, oneStep) shouldBe Seq(Canagliflozin)
      ingredientsOf(Canagliflozin100Tablet, oneStep) shouldBe empty
    }
    withMaxHops(2) {
      build()
      ingredientsOf(Canagliflozin100Tablet, table) shouldBe Seq(Canagliflozin)
    }
  }

  it should "report how many concepts of each term type reached an ingredient" in {
    val types = IngredientMapBuilder.conceptTypes(Delta.read[RxNormName](Tables.raw("rxnorm_names")))
    IngredientMapBuilder.coverage(types, firstTable.toDS()) shouldBe Seq(
      TtyCoverage("BN", concepts = 2L, withIngredient = 2L, rows = 3L),
      TtyCoverage("DF", concepts = 1L, withIngredient = 0L, rows = 0L),
      TtyCoverage("IN", concepts = 2L, withIngredient = 2L, rows = 2L),
      TtyCoverage("MIN", concepts = 1L, withIngredient = 1L, rows = 2L),
      TtyCoverage("PIN", concepts = 1L, withIngredient = 1L, rows = 1L),
      TtyCoverage("SBD", concepts = 1L, withIngredient = 1L, rows = 1L),
      TtyCoverage("SCD", concepts = 2L, withIngredient = 2L, rows = 3L),
      TtyCoverage("SCDC", concepts = 3L, withIngredient = 3L, rows = 3L)
    )
  }

  it should "have the schema of RxNormIngredientMap" in {
    firstTable should not be empty
    val written = spark.read.format("delta").load(Tables.raw("rxnorm_ingredient_map")).schema
    written.map(f => f.name -> f.dataType) shouldBe
      Encoders.product[RxNormIngredientMap].schema.map(f => f.name -> f.dataType)
  }

  behavior of "IngredientMapBuilder.edge"

  it should "read a line as RXCUI2 RELA RXCUI1" in {
    // the real line "1373458||CUI|RN|1373464||CUI|tradename_of|": Invokana is the trade name of canagliflozin
    IngredientMapBuilder.edge(RxRel(Canagliflozin, Invokana, "tradename_of")) shouldBe
      Some(IngredientEdge(from = Invokana, to = Canagliflozin))
  }

  it should "keep the five relationships that lead towards an ingredient" in {
    Seq("tradename_of", "form_of", "has_part", "has_ingredient", "consists_of").foreach { rela =>
      IngredientMapBuilder.edge(RxRel("1", "2", rela)) shouldBe Some(IngredientEdge("2", "1"))
    }
  }

  it should "drop the inverse and unrelated relationships" in {
    Seq("has_tradename", "has_form", "part_of", "ingredient_of", "constitutes", "has_dose_form", "isa", "")
      .foreach { rela =>
        IngredientMapBuilder.edge(RxRel("1", "2", rela)) shouldBe None
      }
  }

  it should "drop a line that relates names, not concepts" in {
    IngredientMapBuilder.edge(RxRel("", "", "has_ingredient")) shouldBe None
    IngredientMapBuilder.edge(RxRel("1", "", "has_ingredient")) shouldBe None
    IngredientMapBuilder.edge(RxRel("1", "1", "has_ingredient")) shouldBe None
  }

  behavior of "IngredientMapBuilder.preferredType"

  it should "prefer IN, then PIN, MIN and BN" in {
    IngredientMapBuilder.preferredType(Seq("BN", "MIN", "PIN", "IN")) shouldBe Some("IN")
    IngredientMapBuilder.preferredType(Seq("BN", "MIN", "PIN")) shouldBe Some("PIN")
    IngredientMapBuilder.preferredType(Seq("SY", "BN", "MIN")) shouldBe Some("MIN")
    IngredientMapBuilder.preferredType(Seq("SBD", "BN")) shouldBe Some("BN")
  }

  it should "prefer what the concept is over the type of a synonym" in {
    IngredientMapBuilder.preferredType(Seq("PSN", "SY", "SCD")) shouldBe Some("SCD")
    IngredientMapBuilder.preferredType(Seq("TMSY", "SBDC")) shouldBe Some("SBDC")
  }

  it should "fall back to a synonym type, and to nothing for no types" in {
    IngredientMapBuilder.preferredType(Seq("TMSY", "SY")) shouldBe Some("SY")
    IngredientMapBuilder.preferredType(Nil) shouldBe None
  }
}
