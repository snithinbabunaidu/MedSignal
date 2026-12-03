package medsignal.download.faers

import java.nio.file.Files

import scala.jdk.CollectionConverters._

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FaersManifestSpec extends AnyFlatSpec with should.Matchers {

  private def newFile() = Files.createTempDirectory("medsignal-manifest").resolve("manifest.tsv")

  private val later = ManifestRow(
    "2024Q3",
    "https://x.test/faers_ascii_2024q3.zip",
    "faers_ascii_2024q3.zip",
    62624514L,
    "ab12",
    "2026-12-03T05:00:00Z",
    Seq("DELETED.txt", "DEMO.txt", "DRUG.txt", "INDI.txt", "OUTC.txt", "REAC.txt")
  )
  private val earlier =
    later.copy(quarter = "2015Q1", zipFile = "faers_ascii_2015Q1.zip", bytes = 29L, files = Seq("DEMO.txt"))

  behavior of "FaersManifest"

  it should "return the same rows after write then read, ordered by quarter" in {
    val path = newFile()
    FaersManifest.write(path, Seq(later, earlier)) shouldBe Right(())
    FaersManifest.read(path) shouldBe Right(Seq(earlier, later))
  }

  it should "write a header row and tab-separated values, and leave no temporary file" in {
    val path = newFile()
    FaersManifest.write(path, Seq(earlier))
    val lines = Files.readAllLines(path).asScala.toList
    lines.head shouldBe "quarter\turl\tzipFile\tbytes\tsha256\tdownloadedAt\tfiles"
    lines(1).split("\t").toList shouldBe
      List("2015Q1", later.url, "faers_ascii_2015Q1.zip", "29", "ab12", "2026-12-03T05:00:00Z", "DEMO.txt")
    Files.list(path.getParent).iterator().asScala.map(_.getFileName.toString).toList shouldBe List(
      "manifest.tsv"
    )
  }

  it should "replace the file on a second write" in {
    val path = newFile()
    FaersManifest.write(path, Seq(earlier, later))
    FaersManifest.write(path, Seq(later))
    FaersManifest.read(path) shouldBe Right(Seq(later))
  }

  it should "read a missing file as no rows" in {
    FaersManifest.read(newFile()) shouldBe Right(Seq.empty)
  }

  it should "create the folder when it does not exist" in {
    val path =
      Files.createTempDirectory("medsignal-manifest").resolve("raw").resolve("faers").resolve("manifest.tsv")
    FaersManifest.write(path, Seq(earlier)) shouldBe Right(())
    FaersManifest.read(path) shouldBe Right(Seq(earlier))
  }

  it should "refuse a file with another header, a short line or a size that is not a number" in {
    val path = newFile()
    Files.write(path, Seq("something else").asJava)
    FaersManifest.read(path).left.map(_.contains("unexpected header")) shouldBe Left(true)
    Files.write(path, Seq(FaersManifest.Header, "2015Q1\tonly two").asJava)
    FaersManifest.read(path).left.map(_.contains("line 2: expected 7 fields, found 2")) shouldBe Left(true)
    Files.write(path, Seq(FaersManifest.Header, "2015Q1\tu\tz\tmany\ts\td\tDEMO.txt").asJava)
    FaersManifest.read(path).left.map(_.contains("bytes is not a number")) shouldBe Left(true)
  }
}
