package medsignal.download.faers

import java.nio.file.{Files, Path}
import java.util.zip.ZipFile

import scala.jdk.CollectionConverters._
import scala.util.Using

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FaersUnzipSpec extends AnyFlatSpec with should.Matchers {

  private def tempDir(): Path = Files.createTempDirectory("medsignal-unzip")

  /** A fixture or an in-memory zip written to a temporary file. */
  private def zipFile(bytes: Array[Byte]): Path = Files.write(tempDir().resolve("test.zip"), bytes)

  private def names(dir: Path): List[String] =
    Using.resource(Files.list(dir))(_.iterator().asScala.map(_.getFileName.toString).toList.sorted)

  private def entryBytes(zip: Path, entry: String): Array[Byte] =
    Using.resource(new ZipFile(zip.toFile))(archive =>
      archive.getInputStream(archive.getEntry(entry)).readAllBytes()
    )

  private val fiveTables =
    Seq("DEMO24Q3", "DRUG24Q3", "REAC24Q3", "OUTC24Q3", "INDI24Q3").map(n => s"ASCII/$n.txt" -> "h\r\n1\r\n")

  behavior of "FaersUnzip.classify"

  it should "classify ascii/DEMO24Q3.txt and ASCII/demo15q1.txt as DEMO.txt" in {
    FaersUnzip.classify("ascii/DEMO24Q3.txt") shouldBe Some("DEMO.txt")
    FaersUnzip.classify("ASCII/demo15q1.txt") shouldBe Some("DEMO.txt")
    FaersUnzip.classify("DRUG14Q3.txt") shouldBe Some("DRUG.txt")
    Seq("REAC", "OUTC", "INDI").foreach(t =>
      FaersUnzip.classify(s"ascii/${t}20Q4.TXT") shouldBe Some(s"$t.txt")
    )
  }

  it should "accept a reissued table file whose name ends in _new" in {
    FaersUnzip.classify("ascii/DEMO18Q1_new.txt") shouldBe Some("DEMO.txt")
    FaersUnzip.classify("ascii/DEMO18Q1_old.txt") shouldBe None
  }

  it should "tell the quarter's deleted list from the list of all deleted cases" in {
    FaersUnzip.classify("deleted/ADR19Q1DeletedCases.txt") shouldBe Some("DELETED.txt")
    FaersUnzip.classify("deleted/AllDeletedCases.txt") shouldBe Some("DELETED_ALL.txt")
    FaersUnzip.classify("Deleted/19Q3DeletedCases.txt") shouldBe Some("DELETED.txt")
  }

  it should "ignore RPSR, THER and pdf entries" in {
    Seq(
      "ascii/RPSR24Q3.txt",
      "ASCII/THER24Q3.txt",
      "ascii/demo14q3.pdf",
      "ASCII/ASC_NTS.pdf",
      "Readme.pdf",
      "FAQs.pdf",
      "ASCII/"
    )
      .foreach(name => withClue(name)(FaersUnzip.classify(name) shouldBe None))
  }

  it should "classify a deleted list, and not the folder that holds it" in {
    FaersUnzip.classify("Deleted/DELETE26Q3.txt") shouldBe Some("DELETED.txt")
    FaersUnzip.classify("DELETED/ADR21Q1DeletedCases.txt") shouldBe Some("DELETED.txt")
    FaersUnzip.classify("Deleted/") shouldBe None
    FaersUnzip.classify("Deleted/readme.pdf") shouldBe None
  }

  behavior of "FaersUnzip.extract"

  it should "extract the five tables and the deleted list from tiny_2024q3.zip with unchanged bytes" in {
    val zip = zipFile(FakeFetcher.fixture("tiny_2024q3.zip"))
    val target = tempDir().resolve("2024Q3")
    FaersUnzip.extract(zip, target) shouldBe Right(
      Seq("DELETED.txt", "DEMO.txt", "DRUG.txt", "INDI.txt", "OUTC.txt", "REAC.txt")
    )
    names(target) shouldBe List("DELETED.txt", "DEMO.txt", "DRUG.txt", "INDI.txt", "OUTC.txt", "REAC.txt")
    Files.readAllBytes(target.resolve("DEMO.txt")) shouldBe entryBytes(zip, "ASCII/DEMO24Q3.txt")
    Files.readAllBytes(target.resolve("DELETED.txt")) shouldBe entryBytes(zip, "Deleted/DELETE24Q3.txt")
    new String(Files.readAllBytes(target.resolve("DEMO.txt")), "UTF-8") should include("\r\n")
  }

  it should "extract lower-case names from an older layout, with no deleted list" in {
    val target = tempDir().resolve("2015Q1")
    FaersUnzip.extract(zipFile(FakeFetcher.fixture("tiny_2015Q1.zip")), target) shouldBe
      Right(Seq("DEMO.txt", "DRUG.txt", "INDI.txt", "OUTC.txt", "REAC.txt"))
    names(target) shouldBe List("DEMO.txt", "DRUG.txt", "INDI.txt", "OUTC.txt", "REAC.txt")
  }

  it should "fail, naming the table, when the zip lacks one of the five" in {
    val target = tempDir().resolve("2019Q2")
    val withoutDrug = FakeFetcher.zipOf(fiveTables.filterNot(_._1.contains("DRUG")): _*)
    FaersUnzip.extract(zipFile(withoutDrug), target).left.map(_.contains("missing DRUG.txt")) shouldBe Left(
      true
    )
    Files.exists(target) shouldBe false
  }

  it should "fail when two entries are the same table" in {
    val twice = FakeFetcher.zipOf((fiveTables :+ ("other/demo24q3.txt" -> "x")): _*)
    FaersUnzip
      .extract(zipFile(twice), tempDir())
      .left
      .map(_.contains("more than one entry for DEMO.txt")) shouldBe Left(true)
  }

  it should "fail on a file that is not a zip" in {
    FaersUnzip
      .extract(zipFile("not a zip".getBytes("UTF-8")), tempDir())
      .left
      .map(_.contains("cannot unpack")) shouldBe Left(true)
  }
}
