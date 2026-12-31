package medsignal.api.stock

import java.time.LocalDate

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SiteListsSpec extends AnyFlatSpec with Matchers:

  behavior of "Csv"

  it should "read quoted fields, doubled quotes, CRLF, a byte order mark and blank lines" in {
    Csv.parse("\uFEFFa,b\r\n\r\n\"x, \"\"y\"\"\",\"two\nlines\"\r\n") shouldBe Right(
      Vector(Csv.Record(1, Vector("a", "b")), Csv.Record(3, Vector("x, \"y\"", "two\nlines")))
    )
  }

  it should "refuse a quote that is never closed" in {
    Csv.parse("a\n\"x\n").isLeft shouldBe true
  }

  behavior of "SiteLists.ndc"

  it should "make 11 digits of each dashed form" in {
    SiteLists.ndc("0591-2170-19") shouldBe Right("00591217019")
    SiteLists.ndc("12345-678-90") shouldBe Right("12345067890")
    SiteLists.ndc("12345-6789-0") shouldBe Right("12345678900")
    SiteLists.ndc(" 12345678901 ") shouldBe Right("12345678901")
  }

  it should "refuse ten bare digits and anything else" in {
    SiteLists.ndc("1234567890").left.map(_.contains("dashes")) shouldBe Left(true)
    SiteLists.ndc("12345-678").isLeft shouldBe true
    SiteLists.ndc("5.91E+09").isLeft shouldBe true
  }

  behavior of "SiteLists.stock"

  it should "read every column, a month as its last day" in {
    val rows = SiteLists.stock(
      "NDC,Description,Lot,Expiry,Quantity,Location\n0591-2170-19,Metformin,AB12,02/2027,12,Shelf 3\n00591217005,,,,,"
    )
    rows shouldBe Right(
      Vector(
        StockRow(
          2,
          "00591217019",
          Some("Metformin"),
          Some("AB12"),
          Some(LocalDate.parse("2027-02-28")),
          Some(BigDecimal(12)),
          Some("Shelf 3")
        ),
        StockRow(3, "00591217005", None, None, None, None, None)
      )
    )
  }

  it should "refuse the whole file when one line is bad, and say which" in {
    val result = SiteLists.stock("ndc,quantity\n0591-2170-19,1\nabc,1\n0591-2170-19,-2\n")
    result.left.map(_.map(_.line)) shouldBe Left(List(3, 4))
  }

  it should "refuse a column it does not know" in {
    val result = SiteLists.stock("ndc,patient_name\n0591-2170-19,x\n")
    result.left.map(_.head.reason.contains("patient_name")) shouldBe Left(true)
  }

  it should "refuse a file without an ndc column or without lines" in {
    SiteLists.stock("lot\nA1\n").isLeft shouldBe true
    SiteLists.stock("ndc\n").isLeft shouldBe true
  }

  behavior of "SiteLists.formulary"

  it should "take a name, an ndc or an rxcui" in {
    SiteLists.formulary("name,ndc,rxcui\nmetformin,,\n,0591-2170-19,\n,,6809\n").map(_.size) shouldBe Right(3)
    SiteLists.formulary("name,ndc\n,\nx,\n").map(_.size) shouldBe Right(1)
  }
