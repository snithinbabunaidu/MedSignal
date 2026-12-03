package medsignal.raw.reference.formulary

import java.nio.file.{Files, Path, Paths, StandardCopyOption}

import scala.jdk.CollectionConverters._

import medsignal.common.{Delta, Reject, RunContext, SparkTestSession, StageResult, StageRunner, Tables}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FormularyStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  /** Puts a file where the stage looks for it: `<dataDir>/reference/formulary.csv`. */
  private def install(source: Path): Unit = {
    val target = dataDir.resolve("reference").resolve("formulary.csv")
    Files.createDirectories(target.getParent)
    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
  }

  private def installFixture(name: String): Unit = install(Paths.get(resource(name)))

  /** The repository root: the first folder at or above the working directory that holds `build.sbt`. */
  private def repositoryRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(dir => Files.exists(dir.resolve("build.sbt")))
      .getOrElse(fail("cannot find the repository root"))

  private def committedFile: Path = repositoryRoot.resolve("data/reference/formulary.csv")

  private def table: Array[FormularyDrug] = Delta.read[FormularyDrug](Tables.raw("formulary")).collect()

  private def rejectsOf(ctx: RunContext): Array[Reject] =
    Delta.readOrEmpty[Reject](Tables.ops("rejects")).filter(_.runId == ctx.runId).collect().sortBy(_.line)

  behavior of "FormularyStage"

  it should "load every row of the file into raw.formulary" in {
    installFixture("F6/reference/formulary.csv")
    new FormularyStage().run(testContext()) shouldBe StageResult(3L, 3L, 0L)
    table.toSet shouldBe Set(
      FormularyDrug("1001", "alphadrug", "SGLT2 inhibitor", "Test row one"),
      FormularyDrug("1002", "betadrug", "Fluoroquinolone", "Test row two"),
      FormularyDrug("1003", "gammadrug", "Hospital common", "Test row three")
    )
  }

  it should "not duplicate rows when run twice" in {
    installFixture("F6/reference/formulary.csv")
    new FormularyStage().run(testContext())
    new FormularyStage().run(testContext())
    table should have length 3
  }

  it should "reject a short row and a row without rxcui" in {
    installFixture("F6/bad/reference/formulary.csv")
    val ctx = testContext()
    new FormularyStage().run(ctx) shouldBe StageResult(4L, 2L, 2L)
    table.map(_.rxcui).toSet shouldBe Set("1001", "1003")

    val rejects = rejectsOf(ctx)
    rejects.map(r => (r.source, r.file, r.line, r.reason)) shouldBe Array(
      ("formulary", "formulary.csv", 3L, "expected 4 fields, found 3"),
      ("formulary", "formulary.csv", 5L, "missing rxcui")
    )
    rejects.map(_.raw) shouldBe Array(
      "1002,betadrug,Fluoroquinolone",
      ",deltadrug,Hospital common,No identifier"
    )
  }

  it should "drop a row that was removed from the file" in {
    installFixture("F6/reference/formulary.csv")
    new FormularyStage().run(testContext())
    installFixture("F6/bad/reference/formulary.csv")
    new FormularyStage().run(testContext())
    table.map(_.rxcui).toSet shouldBe Set("1001", "1003")
  }

  it should "be registered under the name raw.formulary and record its metrics through the runner" in {
    installFixture("F6/reference/formulary.csv")
    val stage = StageRunner.load("raw.formulary")
    stage.map(_.getClass.getSimpleName) shouldBe Right("FormularyStage")
    stage.map(StageRunner.run(_, testContext())) shouldBe Right(StageResult(3L, 3L, 0L))
  }

  behavior of "FormularyParser"

  private val header = "rxcui,ingredient,drugClass,reason"

  it should "report every missing field of a row at once" in {
    FormularyParser.parser(header)(",,Hospital common,No name or id") shouldBe Left(
      "missing rxcui; missing ingredient"
    )
  }

  it should "reject a blank line" in {
    FormularyParser.parser(header)("  ") shouldBe Left("blank line")
  }

  it should "reject the second row with the same rxcui" in {
    val loaded = FormularyParser.load(
      header,
      Seq(2L -> "1001,alphadrug,Hospital common,First", 3L -> "1001,alphadrug again,Hospital common,Second")
    )
    loaded.rows.map(_.ingredient) shouldBe Vector("alphadrug")
    loaded.rejects shouldBe Vector(
      RejectedLine(3L, "1001,alphadrug again,Hospital common,Second", "duplicate rxcui")
    )
  }

  it should "find columns by name when the header order changes" in {
    FormularyParser.parser("reason,drugClass,ingredient,rxcui")("Why,Hospital common,alphadrug,1001") shouldBe
      Right(FormularyDrug("1001", "alphadrug", "Hospital common", "Why"))
  }

  behavior of "the committed formulary.csv"

  it should "load with no rejects" in {
    install(committedFile)
    val ctx = testContext()
    val result = new FormularyStage().run(ctx)
    result.rowsRejected shouldBe 0L
    result.rowsOut shouldBe result.rowsIn
    rejectsOf(ctx) shouldBe empty
  }

  it should "follow the format rules" in {
    val lines = Files.readAllLines(committedFile).asScala.toList
    lines.head shouldBe header
    val rows = lines.tail.map(_.split(",", -1).toList)
    all(rows.map(_.length)) shouldBe 4
    rows.map(_(2)).distinct.filterNot(FormularyDrug.classes.contains) shouldBe empty
    all(rows.map(_.head)) should fullyMatch regex """\d+"""
    all(rows.map(_(3).length)) should be < 80
    rows.map(_.head).distinct should have length rows.length.toLong
    lines.foreach(line => withClue(s"'$line': ")(line shouldBe line.trim))
    rows.map(r => (r(2), r(1))) shouldBe rows.map(r => (r(2), r(1))).sorted
    new String(Files.readAllBytes(committedFile), "UTF-8") should (endWith("\n") and not include "\r")
  }
}
