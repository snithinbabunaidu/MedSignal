package medsignal.spl

import io.circe.parser
import medsignal.download.{LabelManifest, ManifestRow}
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path}
import java.time.LocalDateTime
import scala.jdk.CollectionConverters.*

class LabelWriterSpec extends AnyFlatSpec with Matchers with EitherValues:

  private val noon = LocalDateTime.of(2026, 12, 3, 12, 0)

  private def newDataDir(): Path = Files.createTempDirectory("i5")
  private def out(dir: Path): Path = dir.resolve("interchange").resolve("labels")
  private def lines(dir: Path, name: String): Seq[String] =
    Files.readAllLines(out(dir).resolve(name)).asScala.toSeq
  private def sectionFiles(dir: Path): Seq[String] =
    out(dir).toFile.list().toSeq.filter(_.startsWith("sections-")).sorted

  /** Adds a fixture as a downloaded label. */
  private def add(dir: Path, setId: String, fixture: String): Unit =
    val folder = dir.resolve("raw").resolve("dailymed")
    val file = s"$setId/1.xml"
    Files.createDirectories(folder.resolve(setId))
    Files.copy(SplFixtures.path(fixture), folder.resolve(file))
    val row = ManifestRow(setId, 1, "1", "x", "d", 1L, "s", "t", file)
    val manifest = folder.resolve("manifest.tsv")
    LabelManifest.write(manifest, LabelManifest.read(manifest).value :+ row).value

  private def run(dir: Path, at: LocalDateTime = noon, all: Boolean = false): ConvertSummary =
    SplToJsonLines.run(dir, all, at).value

  behavior of "SplToJsonLines"

  it should "write each record as one line of JSON with the contract field names" in {
    val dir = newDataDir()
    add(dir, "a", "brand_boxed.xml")
    val summary = run(dir)
    val written = lines(dir, "sections-20261203-120000.jsonl")
    written.size shouldBe summary.records
    written.foreach { l =>
      parser.parse(l).value.asObject.get.keys.toSeq shouldBe Seq(
        "setId",
        "version",
        "effectiveDate",
        "title",
        "activeIngredients",
        "isBrand",
        "loinc",
        "sectionTitle",
        "text"
      )
    }
    lines(dir, "label_section.ddl") shouldBe SplFixtures.text("label_section.ddl").linesIterator.toSeq
  }

  it should "skip converted labels on the next run and write no file" in {
    val dir = newDataDir()
    add(dir, "a", "generic.xml")
    run(dir)
    run(dir, noon.plusHours(1)).read shouldBe 0
    sectionFiles(dir) shouldBe Seq("sections-20261203-120000.jsonl")
  }

  it should "never write a label version to two files" in {
    val dir = newDataDir()
    add(dir, "a", "generic.xml")
    run(dir)
    add(dir, "b", "brand_boxed.xml")
    run(dir, noon.plusHours(1)).read shouldBe 1
    val ids = sectionFiles(dir).map(f =>
      lines(dir, f).map(l => parser.parse(l).value.hcursor.get[String]("setId").value).toSet
    )
    ids should have size 2
    (ids.head intersect ids.last) shouldBe empty
  }

  it should "refuse to go on after a run that stopped halfway" in {
    val dir = newDataDir()
    add(dir, "a", "generic.xml")
    run(dir)
    Files.delete(out(dir).resolve("converted.tsv"))
    SplToJsonLines.run(dir, all = false, noon.plusHours(1)).isLeft shouldBe true
    run(dir, noon.plusHours(1), all = true).ok shouldBe 1
    sectionFiles(dir) shouldBe Seq("sections-20261203-130000.jsonl")
  }

  it should "append the rejects of a second run after the first run's lines" in {
    val dir = newDataDir()
    add(dir, "b", "broken.xml")
    run(dir).rejected shouldBe 1
    val first = lines(dir, "rejects.jsonl")
    sectionFiles(dir) shouldBe empty
    add(dir, "a", "no_setid.xml")
    run(dir, noon.plusHours(1)).rejected shouldBe 1
    val both = lines(dir, "rejects.jsonl")
    both.take(1) shouldBe first
    both should have size 2
  }

  it should "reject a file that is missing and continue" in {
    val dir = newDataDir()
    add(dir, "a", "generic.xml")
    add(dir, "b", "generic.xml")
    Files.delete(dir.resolve("raw").resolve("dailymed").resolve("a").resolve("1.xml"))
    val summary = run(dir)
    (summary.read, summary.ok, summary.rejected) shouldBe ((2, 1, 1))
  }
