package medsignal.download

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.Files

class LabelManifestSpec extends AnyFlatSpec with Matchers:

  private val row =
    ManifestRow("a", 3, "1", "insulin glargine", "Nov 23, 2026", 12L, "ff", "2026-12-03T00:00:00Z", "a/3.xml")

  behavior of "LabelManifest"

  it should "write then read returns the same rows" in {
    val file = Files.createTempDirectory("i4").resolve("new").resolve("manifest.tsv")
    val rows = Seq(row, row.copy(version = 4, file = "a/4.xml"))
    LabelManifest.write(file, rows) shouldBe Right(())
    LabelManifest.read(file) shouldBe Right(rows)
  }

  it should "read a missing file as no rows" in {
    LabelManifest.read(Files.createTempDirectory("i4").resolve("none.tsv")) shouldBe Right(Nil)
  }

  it should "report a damaged row" in {
    val file = Files.createTempDirectory("i4").resolve("manifest.tsv")
    LabelManifest.write(file, Seq(row))
    Files.writeString(file, Files.readString(file) + "a\tx\n")
    LabelManifest.read(file).isLeft shouldBe true
  }
