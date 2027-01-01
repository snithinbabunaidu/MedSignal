package medsignal.signals.category

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import medsignal.common.{Delta, SparkTestSession, StageResult}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class TermCategoryStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def install(text: String): Unit = {
    val target = dataDir.resolve("reference").resolve(TermCategoryStage.FileName)
    Files.createDirectories(target.getParent)
    Files.write(target, text.getBytes(StandardCharsets.UTF_8))
    ()
  }

  private def table: Set[TermCategory] =
    Delta.read[TermCategory](TermCategoryStage.Path).collect().toSet

  private def committedFile: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(dir => Files.exists(dir.resolve("build.sbt")))
      .getOrElse(fail("cannot find the repository root"))
      .resolve("data/reference/term_categories.csv")

  behavior of "TermCategoryStage"

  it should "load the rows, keep a term with commas and reject an unknown category" in {
    install("term,category\noff label use,product_use\n\"A, B SYNDROME\",device\nPAIN,clinical\n")
    new TermCategoryStage().run(testContext()) shouldBe StageResult(3L, 2L, 1L)
    table shouldBe Set(TermCategory("OFF LABEL USE", "product_use"), TermCategory("A, B SYNDROME", "device"))
  }

  it should "fail when a term has two categories" in {
    install("term,category\nOVERDOSE,product_use\nOVERDOSE,abuse_misuse\n")
    an[IllegalStateException] should be thrownBy new TermCategoryStage().run(testContext())
  }

  it should "load the committed list without a reject and leave the warning terms clinical" in {
    install(new String(Files.readAllBytes(committedFile), StandardCharsets.UTF_8))
    new TermCategoryStage().run(testContext()).rowsRejected shouldBe 0L
    val warnings = Files.readAllLines(committedFile.resolveSibling("fda_warnings.csv"))
    val warned = (1 until warnings.size).flatMap(i => warnings.get(i).split(',')(3).split(';')).toSet
    table.map(_.term).intersect(warned) shouldBe empty
  }
}
