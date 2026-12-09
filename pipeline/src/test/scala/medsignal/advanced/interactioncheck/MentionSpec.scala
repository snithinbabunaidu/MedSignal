package medsignal.advanced.interactioncheck

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class MentionSpec extends AnyFlatSpec with should.Matchers {

  behavior of "Mention"

  it should "match ignoring case" in {
    Mention.mentions("Concomitant use with WARFARIN increases bleeding.", "warfarin") shouldBe true
    Mention.mentions("Ciprofloxacin raises theophylline levels.", "Theophylline") shouldBe true
  }

  it should "not match inside a longer word" in {
    Mention.mentions("Avoid warfarinoid compounds.", "warfarin") shouldBe false
    Mention.mentions("Antiwarfarin effect.", "warfarin") shouldBe false
  }

  it should "match a two-word name across a line break" in {
    Mention.mentions(
      "Monitor glucose with insulin\n  glargine and sulfonylureas.",
      "insulin glargine"
    ) shouldBe true
    Mention.mentions("Monitor glucose with insulin and glargine.", "insulin glargine") shouldBe false
  }

  it should "never match a blank name" in {
    Mention.find("Any text at all.", "") shouldBe None
    Mention.find("Any text at all.", "   ") shouldBe None
  }

  it should "return the containing sentence, at most 300 characters" in {
    Mention.find("First sentence. Use with warfarin\nraises INR. Last one.", "warfarin") shouldBe
      Some("Use with warfarin raises INR.")
    val long = "Warfarin " + ("x" * 400) + "."
    Mention.find(s"Intro. $long", "warfarin").get.length shouldBe Mention.MaxEvidence
  }

  it should "treat regular expression characters in a name literally" in {
    Mention.mentions("Use of a+b is fine.", "a+b") shouldBe true
    Mention.mentions("Use of aab is fine.", "a+b") shouldBe false
  }
}
