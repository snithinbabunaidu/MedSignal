package medsignal.raw.partd

import java.nio.file.{Files, Paths}

import scala.jdk.CollectionConverters._

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** The lines of the sample file, for the specs that need no Spark. */
object PartDSample {

  val FileName: String = "partd_sample.csv"

  val Resource: String = s"I10/raw/partd/$FileName"

  /** Line 1 is the header, as in the reject line numbers. */
  lazy val lines: Vector[String] = {
    val url = Option(getClass.getClassLoader.getResource(Resource))
      .getOrElse(throw new IllegalStateException(s"no test resource $Resource"))
    Files.readAllLines(Paths.get(url.toURI)).asScala.toVector
  }

  def header: String = lines.head

  /** The line with this 1-based line number. */
  def line(number: Int): String = lines(number - 1)
}

class PartDHeaderSpec extends AnyFlatSpec with should.Matchers {

  private val header = PartDSample.header

  private val expected = PartDHeader(
    generic = 1,
    brand = 0,
    manufacturer = 3,
    years = Seq(
      YearColumns(2020, 6, 7),
      YearColumns(2021, 14, 15),
      YearColumns(2022, 22, 23),
      YearColumns(2023, 30, 31),
      YearColumns(2024, 38, 39)
    ),
    fieldCount = 46
  )

  behavior of "PartDHeader"

  it should "find the generic, brand, manufacturer and five year blocks in the real header" in {
    PartDHeader.parse(header) shouldBe Right(expected)
    expected.latestYear shouldBe 2024
  }

  it should "be case-insensitive" in {
    PartDHeader.parse(header.toUpperCase) shouldBe Right(expected)
    PartDHeader.parse(header.toLowerCase) shouldBe Right(expected)
  }

  it should "fail without Gnrc_Name" in {
    PartDHeader.parse(header.replace("Gnrc_Name", "Generic")) shouldBe Left("missing column Gnrc_Name")
  }

  it should "fail without Brnd_Name" in {
    PartDHeader.parse(header.replace("Brnd_Name", "Brand")) shouldBe Left("missing column Brnd_Name")
  }

  it should "fail without Mftr_Name" in {
    PartDHeader.parse(header.replace("Mftr_Name", "Maker")) shouldBe Left("missing column Mftr_Name")
  }

  it should "fail without any year block" in {
    PartDHeader.parse("Brnd_Name,Gnrc_Name,Tot_Mftr,Mftr_Name") shouldBe Left(
      "no year block: no column named Tot_Clms_<yyyy>"
    )
  }

  it should "fail when a year has claims but no beneficiaries column" in {
    PartDHeader.parse("Brnd_Name,Gnrc_Name,Mftr_Name,Tot_Clms_2024") shouldBe Left(
      "Tot_Clms_2024 has no Tot_Benes_2024 column"
    )
  }

  it should "find the columns wherever they are" in {
    PartDHeader.parse("Tot_Benes_2023,Mftr_Name,Tot_Clms_2023,Gnrc_Name,Brnd_Name") shouldBe Right(
      PartDHeader(
        generic = 3,
        brand = 4,
        manufacturer = 1,
        years = Seq(YearColumns(2023, 2, 0)),
        fieldCount = 5
      )
    )
  }

  it should "ignore a byte order mark and quotes around the names" in {
    val byteOrderMark = 0xfeff.toChar.toString
    PartDHeader.parse(byteOrderMark + header) shouldBe Right(expected)
    PartDHeader.parse(
      """"Brnd_Name","Gnrc_Name","Mftr_Name","Tot_Clms_2024","Tot_Benes_2024""""
    ) shouldBe Right(
      PartDHeader(
        generic = 1,
        brand = 0,
        manufacturer = 2,
        years = Seq(YearColumns(2024, 3, 4)),
        fieldCount = 5
      )
    )
  }
}
