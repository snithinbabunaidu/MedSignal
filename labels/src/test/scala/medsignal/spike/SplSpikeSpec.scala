package medsignal.spike

import com.phasmidsoftware.xmldoc.json.{JsonLines, SparkSchema}
import com.phasmidsoftware.xmldoc.xml.{Extractor, GenericElement}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.io.File
import java.nio.file.Files
import scala.util.Try
import scala.xml.{Elem, XML}

class SplSpikeSpec extends AnyFlatSpec with Matchers:

  import SplSpikeSpec.*

  private def fixture(name: String): File = new File(getClass.getResource(s"/F5/$name.xml").toURI)
  private def sections(name: String): Seq[LabelSection] = SplSpike.labelSections(fixture(name)).get
  private def text(name: String, loinc: String): String = sections(name).find(_.loinc == loinc).get.text
  private def plain(e: Elem): String = SplSpike.plainText(GenericElement.fromElem(e))

  private val plrLabels = Seq("brand_boxed", "generic", "combination", "tables")
  private val allLabels = plrLabels :+ "old_format"

  behavior of "document metadata"

  it should "read setId, version and effective date" in {
    val doc = SplSpike.readDocument(fixture("brand_boxed")).get
    doc.maybeSetId.map(_._root) shouldBe Some("482dcc92-b47f-4ea6-854a-f5ac2aea7842")
    doc.maybeVersionNumber.map(_._value) shouldBe Some(6)
    doc.maybeEffectiveTime.map(_._value) shouldBe Some("20261019")
  }

  it should "report a missing setId, not take one from a related document" in {
    val noSetId = XML.loadString(
      """<document xmlns="urn:hl7-org:v3"><relatedDocument><setId root="other"/></relatedDocument>
        |<component><structuredBody><component><section/></component></structuredBody></component></document>""".stripMargin
    )
    Extractor.extract[SplDocument](noSetId).get.maybeSetId shouldBe None
    // XmlDoc's fallback for a required field: this is why the model uses maybe fields
    Extractor.extract[RequiredSetId](noSetId).get.setId._root shouldBe "other"
  }

  it should "fail on a String field when the element has mixed content" in {
    Extractor.extract[StringTitle](XML.loadFile(fixture("brand_boxed"))).isFailure shouldBe true
  }

  behavior of "sections"

  it should "find the adverse reactions section in every PLR label" in {
    plrLabels.foreach(name => withClue(name)(text(name, "34084-4") should not be empty))
  }

  it should "find every section that the XML has, in document order" in {
    allLabels.foreach { name =>
      val expected = (XML.loadFile(fixture(name)) \\ "section").map(s => (s \ "code" \ "@code").text)
      withClue(name)(
        SplSpike.readDocument(fixture(name)).get.sections.map(_.code.getOrElse("")) shouldBe expected
      )
    }
  }

  it should "include subsection text in the parent" in {
    val doc = SplSpike.readDocument(fixture("brand_boxed")).get
    val parent = doc.sections.find(_.code.contains("34084-4")).get
    val sub = parent.subsections.head
    sub.maybeTitle.map(SplSpike.plainText) shouldBe Some("6.1 Clinical Trials Experience")
    SplSpike.sectionText(parent) should include(SplSpike.sectionText(sub))
    SplSpike.sectionText(parent) should include(
      "Because clinical trials are conducted under widely varying conditions"
    )
  }

  it should "leave out the highlights copy of a section" in {
    val xml = XML.loadString(
      """<section><text><paragraph>Full.</paragraph></text>
        |<excerpt><highlight><text>Short.</text></highlight></excerpt></section>""".stripMargin
    )
    SplSpike.sectionText(Extractor.extract[Section](xml).get) shouldBe "Full."
  }

  it should "show that an old-format label has no 43685-7" in {
    val codes = sections("old_format").map(_.loinc)
    codes should not contain "43685-7"
    codes should contain allOf ("34071-1", "42232-9", "34084-4", "34073-7")
  }

  it should "find wanted sections nested in wanted sections in the old format" in {
    val precautions = sections("old_format").filter(_.loinc == "42232-9")
    precautions should have size 4
    precautions.tail.foreach(nested => precautions.head.text should include(nested.text))
  }

  behavior of "plain text"

  it should "flatten a table" in {
    val t = text("tables", "34084-4")
    t should include("Dizziness 28 8") // three cells of one row
    plrLabels.foreach(name => sections(name).foreach(s => s.text should not include "</"))
  }

  it should "not break a word at an inline element or join two" in {
    plain(
      <text>in <content>vitr</content>o and <content>bold</content> text</text>
    ) shouldBe "in vitro and bold text"
  }

  it should "put paragraphs, items and rows on lines and cells on one" in {
    val xml = <text><paragraph>a
      b</paragraph><list><item>c</item><item>d<br/>e</item></list><table><tr><td><paragraph>f</paragraph></td><td>g</td></tr></table></text>
    plain(xml) shouldBe "a b\nc\nd\ne\nf g"
  }

  behavior of "product data"

  it should "find two active ingredients in the combination label" in {
    SplSpike.readProducts(fixture("combination")).get.activeIngredients shouldBe
      Seq("SITAGLIPTIN PHOSPHATE", "METFORMIN HYDROCHLORIDE")
  }

  it should "read a product name that contains an element" in {
    SplSpike.readProducts(fixture("combination")).get.products.head.name shouldBe Some("JANUMET XR")
  }

  it should "tell brand labels from generic ones" in {
    allLabels.filter(n => SplSpike.isBrand(SplSpike.readProducts(fixture(n)).get)) shouldBe
      Seq("brand_boxed", "combination", "tables")
  }

  it should "not call an NDA sold under its generic name a brand" in {
    def generic(s: String) = GenericElement.fromElem(<name>{s}</name>)
    val product = Product(
      Some(generic("Zolpidem Tartrate")),
      Some(EntityWithGeneric(Some(GenericMedicine(Some(generic("zolpidem tartrate"))))))
    )
    SplSpike.isBrand(SplSpike.ProductData(Seq(product), Nil, Seq("C73594"))) shouldBe false
  }

  behavior of "JSON and schema"

  it should "name the contract's fields in order, in both" in {
    val s = LabelSection("s", 1, "20260101", "t", Seq("A", "B"), true, "34084-4", None, "x")
    JsonLines.line(s) shouldBe
      """{"setId":"s","version":1,"effectiveDate":"20260101","title":"t","activeIngredients":["A","B"],"isBrand":true,"loinc":"34084-4","sectionTitle":null,"text":"x"}"""
    SparkSchema.ddl[LabelSection] shouldBe
      "`setId` STRING, `version` INT, `effectiveDate` STRING, `title` STRING, `activeIngredients` ARRAY<STRING>, `isBrand` BOOLEAN, `loinc` STRING, `sectionTitle` STRING, `text` STRING"
  }

  it should "reject a truncated file as a failure, not an exception" in {
    val f = Files.createTempFile("truncated", ".xml")
    Files.writeString(f, """<document xmlns="urn:hl7-org:v3"><setId root="x"/>""")
    val result = Try(SplSpike.labelSections(f.toFile)).get
    Files.delete(f)
    result.isFailure shouldBe true
  }

object SplSpikeSpec:
  final case class RequiredSetId(setId: IdRoot) derives Extractor
  final case class StringTitle(title: String) derives Extractor
