package medsignal.spl

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.file.{Files, Path, Paths}

object SplFixtures:
  def path(name: String): Path = Paths.get(getClass.getResource(s"/I5/$name").toURI)
  def text(name: String): String = Files.readString(path(name))

class SplExtractorSpec extends AnyFlatSpec with Matchers with EitherValues:

  private def records(name: String): Seq[LabelSection] =
    SplExtractor.extract(name, SplFixtures.text(s"$name.xml")).value

  private def reject(xml: String): LabelReject = SplExtractor.extract("f", xml).left.value

  private def label(sections: String, version: String = "1"): String =
    s"""<document xmlns="urn:hl7-org:v3"><title>T</title><effectiveTime value="20260101"/>
       |<setId root="s"/><versionNumber value="$version"/>
       |<component><structuredBody>$sections</structuredBody></component></document>""".stripMargin

  private def section(code: String, inner: String): String =
    s"""<component><section><code code="$code"/>$inner</section></component>"""

  behavior of "SplExtractor"

  it should "yield the brand label's boxed warning and adverse reactions with setId, version and date" in {
    val found = records("brand_boxed")
    found.map(_.loinc) should contain allOf ("34066-1", "34084-4")
    found.map(r => (r.setId, r.version, r.effectiveDate)).distinct shouldBe
      Seq(("482dcc92-b47f-4ea6-854a-f5ac2aea7842", 6, "20261019"))
  }

  it should "keep subsection text inside the parent section text" in {
    val text = records("brand_boxed").find(_.loinc == "34084-4").get.text
    text.linesIterator.toSeq should contain("6.1 Clinical Trials Experience")
    text should include("Because clinical trials are conducted under widely varying conditions")
  }

  it should "find two active ingredients in a combination label" in {
    records("combination").head.activeIngredients shouldBe
      Seq("SITAGLIPTIN PHOSPHATE", "METFORMIN HYDROCHLORIDE")
  }

  it should "read active ingredients in the form before mid-2009" in {
    val product =
      """<component><section><subject><manufacturedProduct><manufacturedMedicine><activeIngredient>
        |<activeIngredientSubstance><name>Heparin Sodium</name><activeMoiety><activeMoiety><name>Heparin</name>
        |</activeMoiety></activeMoiety></activeIngredientSubstance></activeIngredient>
        |<inactiveIngredient><inactiveIngredientSubstance><name>Water</name></inactiveIngredientSubstance>
        |</inactiveIngredient></manufacturedMedicine></manufacturedProduct></subject></section></component>""".stripMargin
    val xml = label(product + section("34084-4", "<text>a</text>"))
    SplExtractor.extract("f", xml).value.head.activeIngredients shouldBe Seq("Heparin Sodium")
  }

  it should "write the set id in lower case" in {
    val xml = label(section("34084-4", "<text>a</text>")).replace("root=\"s\"", "root=\"0413F511\"")
    SplExtractor.extract("f", xml).value.head.setId shouldBe "0413f511"
  }

  it should "set isBrand for the brand fixture and not for the generic" in {
    records("brand_boxed").forall(_.isBrand) shouldBe true
    records("generic").exists(_.isBrand) shouldBe false
  }

  it should "yield the old-format label's 34071-1 and 42232-9 sections, nested ones of one code once" in {
    val codes = records("old_format").map(_.loinc)
    codes should contain allOf ("34071-1", "42232-9", "34073-7", "34084-4")
    codes.count(_ == "42232-9") shouldBe 1
  }

  it should "keep a nested section of a different code" in {
    val inner = section("34073-7", "<text>inner</text>")
    val found = SplExtractor.extract("f", label(section("42232-9", s"<text>outer</text>$inner"))).value
    found.map(r => (r.loinc, r.text)) shouldBe Seq(("42232-9", "outer\ninner"), ("34073-7", "inner"))
  }

  it should "leave out a wanted section without text" in {
    val xml = label(section("34084-4", "<text> </text>") + section("34066-1", "<text>a</text>"))
    SplExtractor.extract("f", xml).value.map(_.loinc) shouldBe Seq("34066-1")
  }

  it should "reject a label with none of the wanted codes" in {
    reject(label(section("34067-9", "<text>a</text>"))).reason shouldBe "no wanted section"
  }

  it should "reject truncated XML with an xml parse reason" in {
    val r = reject(SplFixtures.text("broken.xml"))
    r.reason should startWith("xml parse: ")
    r.raw should have length 500
  }

  it should "reject a missing setId, versionNumber or effectiveTime" in {
    reject(SplFixtures.text("no_setid.xml")).reason shouldBe "missing setId"
    val xml = label(section("34084-4", "<text>a</text>"))
    reject(xml.replace("""<versionNumber value="1"/>""", "")).reason shouldBe "missing versionNumber"
    reject(xml.replace("""<effectiveTime value="20260101"/>""", "")).reason shouldBe "missing effectiveTime"
    reject(label("", "x")).reason shouldBe "versionNumber is not a number"
  }

  it should "give None for the title of a section without one" in {
    val xml = label(section("34084-4", "<title/><text>a</text>") + section("34066-1", "<text>b</text>"))
    SplExtractor.extract("f", xml).value.map(_.sectionTitle) shouldBe Seq(None, None)
  }
