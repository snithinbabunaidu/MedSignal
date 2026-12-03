package medsignal.spl

import com.phasmidsoftware.xmldoc.xml.GenericElement
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.xml.Elem

class PlainTextSpec extends AnyFlatSpec with Matchers:

  private def plain(e: Elem): String = PlainText.render(GenericElement.fromElem(e))

  behavior of "PlainText"

  it should "make paragraphs lines" in {
    plain(<text><paragraph>a
      b</paragraph><paragraph>c<br/>d</paragraph></text>) shouldBe "a b\nc\nd"
  }

  it should "make list items lines" in {
    plain(<text><list><item>a</item><item>b</item></list></text>) shouldBe "a\nb"
  }

  it should "keep the bullet caption on the line of its item" in {
    plain(<text><list><item><caption>*</caption>a</item></list></text>) shouldBe "* a"
    plain(<text><table><caption>Table 1</caption><tr><td>a</td></tr></table></text>) shouldBe "Table 1\na"
  }

  it should "separate table cells by one space and rows by newline" in {
    plain(
      <text><table><tr><td><paragraph>a</paragraph></td><td>b</td></tr><tr><th>c</th><td>d</td></tr></table></text>
    ) shouldBe "a b\nc d"
  }

  it should "not break a word at inline content or join two" in {
    plain(<text>in <content>vitr</content>o and <content>bold</content> text</text>) shouldBe
      "in vitro and bold text"
  }

  it should "collapse whitespace runs" in {
    plain(<text><paragraph> a {" \t"} b </paragraph><paragraph> </paragraph></text>) shouldBe "a b"
  }

  it should "give the same string when rendering twice" in {
    val e = GenericElement.fromElem(<text>a<list><item>b</item></list></text>)
    PlainText.render(e) shouldBe PlainText.render(e)
  }
