package medsignal.raw.reference.warnings

import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.sql.Date

import scala.jdk.CollectionConverters._

import medsignal.common.{Delta, Reject, RunContext, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.raw.reference.formulary.{FormularyDrug, FormularyStage}
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FdaWarningStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val testFormulary = Seq(
    FormularyDrug("1001", "alphadrug", "SGLT2 inhibitor", "Test row one"),
    FormularyDrug("1002", "betadrug", "Sleep drug", "Test row two")
  )

  /** Puts a file where a stage looks for it: `<dataDir>/reference/<name>`. */
  private def install(source: Path, name: String): Unit = {
    val destination = dataDir.resolve("reference").resolve(name)
    Files.createDirectories(destination.getParent)
    Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING)
  }

  /** The small formulary in `raw.formulary` and the fixture as the warnings file. */
  private def prepare(fixture: String): Unit = {
    Delta.overwrite(testFormulary.toDS(), Tables.raw("formulary"))
    install(Paths.get(resource(fixture)), "fda_warnings.csv")
  }

  /** The repository root: the first folder at or above the working directory that holds `build.sbt`. */
  private def repositoryRoot: Path =
    Iterator
      .iterate(Option(Paths.get("").toAbsolutePath))(_.flatMap(dir => Option(dir.getParent)))
      .takeWhile(_.isDefined)
      .flatten
      .find(dir => Files.exists(dir.resolve("build.sbt")))
      .getOrElse(fail("cannot find the repository root"))

  private def committed(name: String): Path = repositoryRoot.resolve("data/reference").resolve(name)

  private def table: Array[FdaWarning] = Delta.read[FdaWarning](Tables.raw("fda_warning")).collect()

  private def rejectsOf(ctx: RunContext): Array[Reject] =
    Delta.readOrEmpty[Reject](Tables.ops("rejects")).filter(_.runId == ctx.runId).collect().sortBy(_.line)

  private val good = "I8/reference/fda_warnings.csv"
  private val bad = "I8/bad/reference/fda_warnings.csv"

  behavior of "FdaWarningStage"

  it should "load every row of the file into raw.fda_warning" in {
    prepare(good)
    new FdaWarningStage().run(testContext()) shouldBe StageResult(3L, 3L, 0L)
    table.map(w => (w.warningId, w.scope, w.target, w.sourceUrl)).toSet shouldBe Set(
      ("2015-testclass-ketoacidosis", "class", "SGLT2 inhibitor", "https://www.fda.gov/test/one"),
      ("2017-alphadrug-amputation", "drug", "1001", "https://www.fda.gov/test/two"),
      ("2019-betadrug-sleepwalking", "drug", "1002", "https://www.fda.gov/test/three")
    )
  }

  it should "split terms on semicolons into a sequence" in {
    prepare(good)
    new FdaWarningStage().run(testContext())
    val terms = table.map(w => w.warningId -> w.terms).toMap
    terms("2017-alphadrug-amputation") shouldBe Seq("LEG AMPUTATION", "TOE AMPUTATION", "FOOT AMPUTATION")
    terms("2015-testclass-ketoacidosis") shouldBe Seq("DIABETIC KETOACIDOSIS", "KETOACIDOSIS")
    terms("2019-betadrug-sleepwalking") shouldBe Seq("SOMNAMBULISM")
  }

  it should "parse warningDate as a date" in {
    prepare(good)
    new FdaWarningStage().run(testContext())
    table.map(w => w.warningId -> w.warningDate).toMap shouldBe Map(
      "2015-testclass-ketoacidosis" -> Date.valueOf("2015-05-15"),
      "2017-alphadrug-amputation" -> Date.valueOf("2017-05-16"),
      "2019-betadrug-sleepwalking" -> Date.valueOf("2019-04-30")
    )
  }

  it should "reject a short row, a bad scope, a bad date and an unknown target" in {
    prepare(bad)
    val ctx = testContext()
    new FdaWarningStage().run(ctx) shouldBe StageResult(5L, 1L, 4L)
    table.map(_.warningId) shouldBe Array("2015-testclass-ketoacidosis")

    val rejects = rejectsOf(ctx)
    rejects.map(r => (r.source, r.file, r.line, r.reason)) shouldBe Array(
      ("fda_warning", "fda_warnings.csv", 3L, "expected 6 fields, found 5"),
      ("fda_warning", "fda_warnings.csv", 4L, "scope 'brand' is not drug or class"),
      ("fda_warning", "fda_warnings.csv", 5L, "warningDate '2019/04/30' is not yyyy-MM-dd"),
      ("fda_warning", "fda_warnings.csv", 6L, "target '9999' is not a formulary rxcui")
    )
    rejects.map(_.raw).head shouldBe "2017-alphadrug-amputation,drug,1001,LEG AMPUTATION,2017-05-16"
  }

  it should "not duplicate rows when run twice" in {
    prepare(good)
    new FdaWarningStage().run(testContext())
    new FdaWarningStage().run(testContext())
    table should have length 3
  }

  it should "drop a row that was removed from the file" in {
    prepare(good)
    new FdaWarningStage().run(testContext())
    prepare(bad)
    new FdaWarningStage().run(testContext())
    table.map(_.warningId) shouldBe Array("2015-testclass-ketoacidosis")
  }

  it should "fail when raw.formulary is empty" in {
    prepare(good)
    Delta.overwrite(Seq.empty[FormularyDrug].toDS(), Tables.raw("formulary"))
    val error = the[IllegalStateException] thrownBy new FdaWarningStage().run(testContext())
    error.getMessage shouldBe "raw.formulary is empty; run raw.formulary first"
  }

  it should "be registered under the name raw.fda_warning and record its metrics through the runner" in {
    prepare(good)
    val stage = StageRunner.load("raw.fda_warning")
    stage.map(_.getClass.getSimpleName) shouldBe Right("FdaWarningStage")
    stage.map(_.name) shouldBe Right("raw.fda_warning")
    stage.map(StageRunner.run(_, testContext())) shouldBe Right(StageResult(3L, 3L, 0L))
  }

  it should "write a table whose schema equals FdaWarning" in {
    prepare(good)
    new FdaWarningStage().run(testContext())
    val written = spark.read.format("delta").load(Tables.raw("fda_warning")).schema
    written.map(f => f.name -> f.dataType) shouldBe
      Encoders.product[FdaWarning].schema.map(f => f.name -> f.dataType)
  }

  behavior of "FdaWarningParser"

  private val header = "warningId,scope,target,terms,warningDate,sourceUrl"
  private val targets = WarningTargets.of(testFormulary)
  private val parse = FdaWarningParser.parser(header, targets)

  it should "read a good line" in {
    parse("2017-alphadrug-amputation,drug,1001,LEG AMPUTATION,2017-05-16,https://www.fda.gov/test") shouldBe
      Right(
        FdaWarning(
          "2017-alphadrug-amputation",
          "drug",
          "1001",
          Seq("LEG AMPUTATION"),
          Date.valueOf("2017-05-16"),
          "https://www.fda.gov/test"
        )
      )
  }

  it should "report every broken rule of a line at once" in {
    parse(",brand,,;,30-04-2019,") shouldBe Left(
      "missing warningId; scope 'brand' is not drug or class; missing target; no terms; " +
        "warningDate '30-04-2019' is not yyyy-MM-dd; missing sourceUrl"
    )
  }

  it should "check a class target against the formulary classes and a drug target against the rxcuis" in {
    parse("2015-x-rash,class,Fluoroquinolone,RASH,2015-05-15,https://www.fda.gov/test") shouldBe
      Left("target 'Fluoroquinolone' is not a formulary drugClass")
    parse("2015-x-rash,class,1001,RASH,2015-05-15,https://www.fda.gov/test") shouldBe
      Left("target '1001' is not a formulary drugClass")
    parse("2015-x-rash,drug,SGLT2 inhibitor,RASH,2015-05-15,https://www.fda.gov/test") shouldBe
      Left("target 'SGLT2 inhibitor' is not a formulary rxcui")
  }

  it should "reject a date that is not on the calendar" in {
    parse("2019-x-rash,drug,1001,RASH,2019-02-30,https://www.fda.gov/test") shouldBe
      Left("warningDate '2019-02-30' is not yyyy-MM-dd")
  }

  it should "trim and upper-case terms and drop empty pieces" in {
    FdaWarningParser.splitTerms(" rash ;;Diabetic ketoacidosis; ") shouldBe Seq(
      "RASH",
      "DIABETIC KETOACIDOSIS"
    )
    FdaWarningParser.splitTerms(" ; ") shouldBe empty
  }

  it should "reject a blank line" in {
    parse("  ") shouldBe Left("blank line")
  }

  it should "reject the second row with the same warningId" in {
    val first = "2015-x-rash,drug,1001,RASH,2015-05-15,https://www.fda.gov/first"
    val second = "2015-x-rash,drug,1002,PRURITUS,2016-01-01,https://www.fda.gov/second"
    val loaded = FdaWarningParser.load(header, Seq(2L -> first, 3L -> second), targets)
    loaded.rows.map(_.target) shouldBe Vector("1001")
    loaded.rejects shouldBe Vector(RejectedWarning(3L, second, "duplicate warningId"))
  }

  it should "find columns by name when the header order changes" in {
    val reordered = FdaWarningParser.parser("sourceUrl,warningDate,terms,target,scope,warningId", targets)
    reordered("https://www.fda.gov/test,2015-05-15,RASH,1001,drug,2015-x-rash").map(_.warningId) shouldBe
      Right("2015-x-rash")
  }

  behavior of "the committed fda_warnings.csv"

  it should "load with no rejects against the committed formulary" in {
    install(committed("formulary.csv"), "formulary.csv")
    install(committed("fda_warnings.csv"), "fda_warnings.csv")
    new FormularyStage().run(testContext())
    val ctx = testContext()
    val result = new FdaWarningStage().run(ctx)
    result.rowsRejected shouldBe 0L
    result.rowsOut shouldBe result.rowsIn
    rejectsOf(ctx) shouldBe empty
    table.length.toLong shouldBe result.rowsIn
  }

  it should "follow the format rules" in {
    val file = committed("fda_warnings.csv")
    val lines = Files.readAllLines(file).asScala.toList
    lines.head shouldBe header
    val rows = lines.tail.map(_.split(",", -1).toList)
    all(rows.map(_.length)) shouldBe 6
    rows.map(_.head).distinct should have length rows.length.toLong
    all(rows.map(_.head)) should fullyMatch regex """\d{4}-[a-z0-9]+(-[a-z0-9]+)+"""
    all(rows.map(_(1))) should (be("drug") or be("class"))
    all(rows.map(_(3))) should fullyMatch regex """[A-Z0-9' -]+(;[A-Z0-9' -]+){0,5}"""
    rows.flatMap(_(3).split(';')).foreach(term => withClue(s"'$term': ")(term shouldBe term.trim))
    all(rows.map(_(4))) should fullyMatch regex """\d{4}-\d{2}-\d{2}"""
    all(rows.map(_(4))) should be >= "2015-01-01"
    rows.foreach(row => withClue(s"${row.head}: ")(row.head.take(4) shouldBe row(4).take(4)))
    // an FDA page, or the archived copy of one for the pages the FDA took off its site
    all(rows.map(_(5))) should fullyMatch regex
      """(https://web\.archive\.org/web/\d{14}/)?https://www\.fda\.gov/\S+"""
    lines.foreach(line => withClue(s"'$line': ")(line shouldBe line.trim))
    rows.map(r => (r(4), r.head)) shouldBe rows.map(r => (r(4), r.head)).sorted
    new String(Files.readAllBytes(file), "UTF-8") should (endWith("\n") and not include "\r")
  }
}
