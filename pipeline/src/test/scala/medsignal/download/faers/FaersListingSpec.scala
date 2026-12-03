package medsignal.download.faers

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FaersListingSpec extends AnyFlatSpec with should.Matchers {

  private val pageUrl = "https://fis.fda.gov/extensions/FPD-QDE-FAERS/FPD-QDE-FAERS.html"
  private val savedPage = new String(FakeFetcher.fixture("listing.html"), "UTF-8")
  private val first = FaersQuarter(2014, 3)

  behavior of "FaersListing.links"

  it should "find every quarter link in the saved page" in {
    val all = FaersListing.links(savedPage, pageUrl, FaersQuarter(2012, 4))
    all.map(_._1.label).head shouldBe "2012Q4"
    all.map(_._1.label).last shouldBe "2026Q3"
    all should have length 56
    all.map(_._1) shouldBe all.map(_._1).sorted
    all.map(_._1).distinct should have length 56
    all.foreach { case (_, url) =>
      url should (startWith("https://fis.fda.gov/content/Exports/faers_ascii_") and endWith(".zip"))
    }
  }

  it should "list the 49 quarters from 2014Q3 to 2026Q3 with none missing" in {
    val quarters = FaersListing.links(savedPage, pageUrl, first).map(_._1)
    val expected =
      for (
        year <- 2014 to 2026; q <- 1 to 4; quarter = FaersQuarter(year, q)
        if FaersQuarter.ordering.gteq(quarter, first) && (year < 2026 || q <= 3)
      ) yield quarter
    quarters shouldBe expected
    quarters should have length 49
  }

  it should "accept upper and lower case q" in {
    val html =
      """<a href="https://x.test/faers_ascii_2024q3.zip">a</a> <a href="https://x.test/faers_ascii_2025Q1.zip">b</a>"""
    FaersListing.links(html, pageUrl, first) shouldBe Seq(
      FaersQuarter(2024, 3) -> "https://x.test/faers_ascii_2024q3.zip",
      FaersQuarter(2025, 1) -> "https://x.test/faers_ascii_2025Q1.zip"
    )
  }

  it should "drop quarters before 2014Q3" in {
    val html = Seq("2013q4", "2014q2", "2014q3", "2014q4")
      .map(q => s"""<a href="https://x.test/faers_ascii_$q.zip">a</a>""")
      .mkString
    FaersListing.links(html, pageUrl, first).map(_._1.label) shouldBe Seq("2014Q3", "2014Q4")
  }

  it should "resolve a relative link" in {
    val html =
      """<a href="/content/Exports/faers_ascii_2024q3.zip">a</a> <a href='faers_ascii_2024q4.zip'>b</a>"""
    FaersListing.links(html, pageUrl, first).map(_._2) shouldBe Seq(
      "https://fis.fda.gov/content/Exports/faers_ascii_2024q3.zip",
      "https://fis.fda.gov/extensions/FPD-QDE-FAERS/faers_ascii_2024q4.zip"
    )
  }

  it should "keep a quarter once when it is linked twice, and ignore the XML files" in {
    val html =
      """<a href="https://x.test/faers_ascii_2024q3.zip">a</a>
        |<a href="https://x.test/faers_xml_2024q3.zip">x</a>
        |<a href="https://x.test/faers_ascii_2024q3.zip">again</a>""".stripMargin
    FaersListing.links(html, pageUrl, first) shouldBe Seq(
      FaersQuarter(2024, 3) -> "https://x.test/faers_ascii_2024q3.zip"
    )
  }

  it should "find nothing in a page without links" in {
    FaersListing.links("<html><body>rendered by script</body></html>", pageUrl, first) shouldBe empty
  }

  behavior of "FaersQuarter"

  it should "parse 2024q3 and 2024Q3 to label 2024Q3" in {
    FaersQuarter.parse("2024q3").map(_.label) shouldBe Right("2024Q3")
    FaersQuarter.parse(" 2024Q3 ").map(_.label) shouldBe Right("2024Q3")
  }

  it should "reject anything that is not a quarter" in {
    FaersQuarter.parse("2024Q5").isLeft shouldBe true
    FaersQuarter.parse("24Q3").isLeft shouldBe true
    FaersQuarter.parse("").isLeft shouldBe true
  }

  it should "order 2014Q4 before 2015Q1" in {
    Seq(FaersQuarter(2015, 1), FaersQuarter(2014, 4), FaersQuarter(2014, 3)).sorted.map(_.label) shouldBe
      Seq("2014Q3", "2014Q4", "2015Q1")
  }
}
