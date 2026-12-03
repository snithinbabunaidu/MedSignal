package medsignal.raw.partd

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PartDLineParserSpec extends AnyFlatSpec with should.Matchers {

  private val header: PartDHeader =
    PartDHeader.parse(PartDSample.header).fold(message => fail(message), identity)

  private val parse: String => LineResult = PartDLineParser.parser(header)

  /** A short header, for lines written in the test. */
  private val small: PartDHeader = PartDHeader
    .parse("Brnd_Name,Gnrc_Name,Tot_Mftr,Mftr_Name,Tot_Clms_2023,Tot_Benes_2023,Tot_Clms_2024,Tot_Benes_2024")
    .fold(message => fail(message), identity)

  behavior of "PartDLineParser"

  it should "give one row per year with claims, genericName and brandName for an Overall line" in {
    PartDLineParser.parse(header)(PartDSample.line(2)) shouldBe Rows(
      Seq(
        PartDDrug(2020, "Pen Needle, Diabetic", "1st Tier Unifine Pentips", 4457L, Some(1595L)),
        PartDDrug(2021, "Pen Needle, Diabetic", "1st Tier Unifine Pentips", 3708L, Some(1313L)),
        PartDDrug(2022, "Pen Needle, Diabetic", "1st Tier Unifine Pentips", 2501L, Some(1147L)),
        PartDDrug(2023, "Pen Needle, Diabetic", "1st Tier Unifine Pentips", 1613L, Some(699L)),
        PartDDrug(2024, "Pen Needle, Diabetic", "1st Tier Unifine Pentips", 378L, Some(213L))
      )
    )
  }

  it should "keep a quoted name with a comma as one field" in {
    PartDLineParser.parse(small)(
      """Brand A,"Sodium, Potassium, Magnesium",1,Overall,10,5,20,6"""
    ) shouldBe Rows(
      Seq(
        PartDDrug(2023, "Sodium, Potassium, Magnesium", "Brand A", 10L, Some(5L)),
        PartDDrug(2024, "Sodium, Potassium, Magnesium", "Brand A", 20L, Some(6L))
      )
    )
  }

  it should "give None for blank beneficiaries" in {
    parse(PartDSample.line(4)) match {
      case Rows(rows) =>
        rows.map(r => (r.year, r.totalClaims, r.totalBeneficiaries)) shouldBe Seq(
          (2020, 25L, None),
          (2021, 35L, Some(12L)),
          (2022, 40L, Some(14L)),
          (2023, 45L, Some(15L)),
          (2024, 50L, Some(16L))
        )
      case other => fail(s"expected rows, got $other")
    }
  }

  it should "give None for beneficiaries that are not a number" in {
    PartDLineParser.parse(small)("Brand A,Generic A,1,Overall,10,*,20,6") shouldBe Rows(
      Seq(
        PartDDrug(2023, "Generic A", "Brand A", 10L, None),
        PartDDrug(2024, "Generic A", "Brand A", 20L, Some(6L))
      )
    )
  }

  it should "give no row for a year with blank claims" in {
    parse(PartDSample.line(6)) match {
      case Rows(rows) =>
        rows.map(_.year) shouldBe Seq(2021, 2022, 2023, 2024)
        rows.map(_.brandName).distinct shouldBe Seq("Betadrug XR")
        rows.map(_.genericName).distinct shouldBe Seq("Betadrug Hydrochloride")
      case other => fail(s"expected rows, got $other")
    }
    PartDLineParser.parse(small)("Brand A,Generic A,1,Overall,,,,") shouldBe Rows(Nil)
  }

  it should "skip a manufacturer line, not reject it" in {
    parse(PartDSample.line(3)) shouldBe ManufacturerDetail
    parse(PartDSample.line(5)) shouldBe ManufacturerDetail
    // a manufacturer line is not checked further: its counts are never read
    PartDLineParser.parse(small)("Brand A,Generic A,1,Acme Pharma,text,,20,6") shouldBe ManufacturerDetail
  }

  it should "match Overall without regard to case or outer spaces" in {
    PartDLineParser.parse(small)("Brand A,Generic A,1, OVERALL ,10,5,20,6") shouldBe a[Rows]
  }

  it should "report text in a claims cell as Bad" in {
    parse(PartDSample.line(7)) shouldBe Bad("bad Tot_Clms_2020: n/a")
    PartDLineParser.parse(small)("Brand A,Generic A,1,Overall,10,5,12.5,6") shouldBe Bad(
      "bad Tot_Clms_2024: 12.5"
    )
  }

  it should "report a short line as Bad" in {
    parse(PartDSample.line(8)) shouldBe Bad("expected 46 fields, found 6")
    parse("") shouldBe Bad("expected 46 fields, found 1")
  }

  it should "report a long line as Bad" in {
    PartDLineParser.parse(small)("Brand A,Generic A,1,Overall,10,5,20,6,7") shouldBe Bad(
      "expected 8 fields, found 9"
    )
  }

  it should "report a missing name as Bad" in {
    PartDLineParser.parse(small)("Brand A, ,1,Overall,10,5,20,6") shouldBe Bad("missing Gnrc_Name")
    PartDLineParser.parse(small)(",Generic A,1,Overall,10,5,20,6") shouldBe Bad("missing Brnd_Name")
  }

  it should "trim outer whitespace of the names and keep the rest as written" in {
    PartDLineParser.parse(small)("""" Brand  A ", Generic a/B* ,1,Overall,10,5,,""") shouldBe Rows(
      Seq(PartDDrug(2023, "Generic a/B*", "Brand  A", 10L, Some(5L)))
    )
  }

  it should "read a doubled quote inside a quoted name as one quote" in {
    PartDLineParser.parse(small)("""Brand A,"Needle 5/16"" Long",1,Overall,10,5,,""") shouldBe Rows(
      Seq(PartDDrug(2023, "Needle 5/16\" Long", "Brand A", 10L, Some(5L)))
    )
  }

  it should "report a line with an unclosed quote as Bad" in {
    PartDLineParser.parse(small)("""Brand A,"Generic A,1,Overall,10,5,20,6""") shouldBe a[Bad]
  }

  it should "read counts with thousands separators or a zero fraction" in {
    PartDLineParser.wholeNumber("4457") shouldBe Some(4457L)
    PartDLineParser.wholeNumber(" 1,234,567 ") shouldBe Some(1234567L)
    PartDLineParser.wholeNumber("4457.0") shouldBe Some(4457L)
    PartDLineParser.wholeNumber("12,34") shouldBe None
    PartDLineParser.wholeNumber("12.5") shouldBe None
    PartDLineParser.wholeNumber("-3") shouldBe None
    PartDLineParser.wholeNumber("") shouldBe None
    PartDLineParser.parse(small)("""Brand A,Generic A,1,Overall,"1,234",5,20.0,6""") shouldBe Rows(
      Seq(
        PartDDrug(2023, "Generic A", "Brand A", 1234L, Some(5L)),
        PartDDrug(2024, "Generic A", "Brand A", 20L, Some(6L))
      )
    )
  }

  it should "remove a trailing carriage return" in {
    PartDLineParser.parse(small)("Brand A,Generic A,1,Overall,10,5,20,6\r") shouldBe Rows(
      Seq(
        PartDDrug(2023, "Generic A", "Brand A", 10L, Some(5L)),
        PartDDrug(2024, "Generic A", "Brand A", 20L, Some(6L))
      )
    )
  }
}
