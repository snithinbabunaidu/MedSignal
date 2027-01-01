package medsignal.quality

import com.typesafe.config.{Config, ConfigFactory}
import medsignal.common.Settings
import org.apache.spark.sql.Encoders
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class QualitySettingsSpec extends AnyFlatSpec with should.Matchers with EitherValues {

  /** The shipped defaults with `overrides` on top. */
  private def withOverrides(overrides: String): Config =
    ConfigFactory.parseString(overrides).withFallback(Settings.config).resolve()

  behavior of "QualitySettings.fromConfig"

  it should "read the shipped defaults of conf.d/C5.conf" in {
    val settings = QualitySettings.fromConfig(Settings.config).value
    settings.rowCount shouldBe RowCountLimits(
      maxDropShare = 0.05,
      maxGrowthShare = 0.50,
      appendOnly = Set("results.ChangeEvent")
    )
    settings.rejects shouldBe RejectLimits(
      maxShare = 0.01,
      perStage = Map(
        "labeltext.extract" -> 0.03,
        "clean.case_drug" -> 0.03,
        "raw.fda_safety_communication" -> 0.2
      )
    )
    settings.rejects.allowed("labeltext.extract") shouldBe 0.03
    settings.rejects.allowed("raw.faers") shouldBe 0.01
    settings.maxAgeDays shouldBe
      Map("raw.faers" -> 200, "raw.labels" -> 7, "raw.recalls" -> 14, "raw.rxnorm" -> 200)
    settings.extraction shouldBe ExtractionLimits(tolerance = 0.0, minPrecision = 0.0, minRecall = 0.0)
  }

  it should "list every clean and result table of the contracts with its keys" in {
    val tables = QualitySettings.fromConfig(Settings.config).value.tables
    tables.map(_.table) shouldBe Seq(
      "clean.drug_xref",
      "clean.case",
      "clean.case_drug",
      "clean.case_reaction",
      "clean.case_outcome",
      "clean.case_indication",
      "clean.label_version",
      "clean.recall",
      "results.Drug",
      "results.Label",
      "results.LabeledReaction",
      "results.AdverseEventStat",
      "results.Signal",
      "results.Recall",
      "results.ChangeEvent",
      "results.TriageDecision"
    )
    tables.forall(_.keys.nonEmpty) shouldBe true
    tables.find(_.table == "clean.case").map(_.keys) shouldBe Some(Seq("caseid"))
    tables.find(_.table == "results.LabeledReaction").map(_.keys) shouldBe
      Some(Seq("setId", "version", "term", "extractorVersion"))
  }

  it should "read a per-stage override written as a quoted key" in {
    val config = withOverrides("""medsignal.quality.rejects.perStage { "raw.faers" = 0.02 }""")
    val rejects = QualitySettings.fromConfig(config).value.rejects
    rejects.allowed("raw.faers") shouldBe 0.02
    rejects.allowed("raw.labels") shouldBe 0.01
  }

  it should "read a per-stage override given as a path, as a system property is" in {
    val config = withOverrides("medsignal.quality.rejects.perStage.raw.faers = 0.02")
    // the override is added to the limits the configuration ships with
    QualitySettings.fromConfig(config).value.rejects.perStage.get("raw.faers") shouldBe Some(0.02)
  }

  it should "read the append-only tables, and none when the list is left out" in {
    val listed =
      withOverrides("""medsignal.quality.rowCount.appendOnly = ["results.ChangeEvent", "ops.log"]""")
    QualitySettings.fromConfig(listed).value.rowCount.appendOnly shouldBe Set(
      "results.ChangeEvent",
      "ops.log"
    )
    val leftOut = Settings.config.withoutPath("medsignal.quality.rowCount.appendOnly")
    QualitySettings.fromConfig(leftOut).value.rowCount.appendOnly shouldBe empty
  }

  it should "name the key when a value is missing or of the wrong type" in {
    val wrongType = withOverrides("medsignal.quality.rowCount.maxDropShare = lots")
    QualitySettings.fromConfig(wrongType).left.value should (
      startWith("medsignal.quality: ") and include("maxDropShare")
    )
    QualitySettings.fromConfig(ConfigFactory.empty()).left.value should include("medsignal.quality")
  }

  behavior of "TableSpec.fromConfig"

  private def tablesOf(list: String): Either[String, Seq[TableSpec]] =
    TableSpec.fromConfig(ConfigFactory.parseString(s"tables = $list"))

  it should "derive the schema from the class name" in {
    val specs =
      tablesOf("""[ { table = "clean.widget", class = "medsignal.quality.Widget", keys = ["id"] } ]""")
    specs.value shouldBe Seq(TableSpec("clean.widget", Seq("id"), Right(Encoders.product[Widget].schema)))
    // the same spec as the typed path gives
    specs.value.head shouldBe TableSpec.of[Widget]("clean.widget")(Fixtures.widgetCheck)
  }

  it should "keep a table whose class does not exist yet, without a schema" in {
    val specs =
      tablesOf("""[ { table = "clean.not_built", class = "medsignal.clean.NotBuiltYet", keys = ["id"] } ]""")
    specs.value.map(spec => (spec.table, spec.keys)) shouldBe Seq(("clean.not_built", Seq("id")))
    specs.value.head.expectedSchema shouldBe Left("class medsignal.clean.NotBuiltYet is not on the classpath")
  }

  it should "accept a table with no class and no keys" in {
    tablesOf("""[ { table = "raw.formulary" } ]""").value shouldBe
      Seq(TableSpec("raw.formulary", Nil, Left("no class is configured for this table")))
  }

  it should "refuse an entry without a table, a table outside the four layers, and a repeated table" in {
    tablesOf("""[ { class = "medsignal.quality.Widget" } ]""").left.value should startWith("tables[0]: ")
    tablesOf("""[ { table = "clean.widget" }, { table = "staging.widget" } ]""").left.value should (
      startWith("tables[1]: ") and include("'staging.widget'")
    )
    tablesOf("""[ { table = "clean.widget" }, { table = "clean.widget" } ]""").left.value shouldBe
      "tables: listed more than once: clean.widget"
  }

  it should "be empty when no tables are listed" in {
    TableSpec.fromConfig(ConfigFactory.empty()).value shouldBe empty
  }

  behavior of "TableSpec.path"

  it should "place a table through Tables" in {
    TableSpec.path("clean.case").value should endWith("/clean/case")
    TableSpec.path("results.Signal").value should endWith("/results/Signal")
    TableSpec.path("raw.formulary").value should endWith("/raw/formulary")
    TableSpec.path("ops.check_result").value should endWith("/ops/check_result")
    TableSpec.path("case").isLeft shouldBe true
    TableSpec.path("clean.").isLeft shouldBe true
  }
}
