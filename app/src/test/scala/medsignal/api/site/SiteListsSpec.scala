package medsignal.api.site

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SiteListsSpec extends AnyFlatSpec with Matchers:

  private def refused(csv: String) = SiteLists.formulary(csv).left.map(_.map(e => (e.line, e.reason)))

  behavior of "Csv"

  it should "read quoted fields, a BOM and Windows line ends, and skip blank lines" in {
    val read = Csv.parse("\uFEFFname,ndc\r\n\"a, \"\"b\"\"\",1\r\n\r\n")
    read.map(_.map(_.cells.toList)) shouldBe Right(Vector(List("name", "ndc"), List("a, \"b\"", "1")))
  }

  it should "read a cell full of quotes in a moment" in {
    val cell = "a" + "\"" * 2000000
    val started = System.nanoTime()
    Csv.parse(s"name\n$cell\n").map(_.size) shouldBe Right(2)
    (System.nanoTime() - started) / 1000000000L should be < 5L
  }

  behavior of "ndc"

  it should "read each dashed form and 11 digits" in {
    List("0591-2170-19", "00591-217-19", "00591-2170-1", "00591-2170-19", "00591217019").map(
      SiteLists.ndc
    ) shouldBe
      List("00591217019", "00591021719", "00591217001", "00591217019", "00591217019").map(Right(_))
  }

  it should "refuse ten bare digits and other text" in {
    SiteLists.ndc("0591217019").isLeft shouldBe true
    SiteLists.ndc("abc").isLeft shouldBe true
  }

  behavior of "formulary"

  it should "take a line with a name, an NDC or an rxcui" in {
    SiteLists.formulary("name,ndc,rxcui\nMetformin,,\n,0591-2170-19,\n,,6809\n").map(_.map(_.line)) shouldBe
      Right(Vector(2, 3, 4))
  }

  it should "refuse the whole file for one bad line, and skip a row of empty cells" in {
    refused("name,ndc\nMetformin,\n,\nx,bad\n") shouldBe Left(List((4, "'bad' is not an NDC")))
  }

  it should "refuse any other column, so that patient data cannot come in" in {
    refused("name,patient\nMetformin,x\n").left.map(_.map(_._2.contains("patient data"))) shouldBe Left(
      List(true)
    )
    refused("name,lot\nMetformin,A1\n").isLeft shouldBe true
  }
