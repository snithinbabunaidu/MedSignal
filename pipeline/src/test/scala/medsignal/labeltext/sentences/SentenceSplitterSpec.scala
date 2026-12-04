package medsignal.labeltext.sentences

import scala.io.Source

import com.fasterxml.jackson.databind.ObjectMapper

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

class SentenceSplitterSpec extends AnyFlatSpec with should.Matchers with ScalaCheckDrivenPropertyChecks {

  private def sentences(text: String): Seq[String] =
    SentenceSplitter.split(text).map(s => text.substring(s.start, s.end))

  private def fixtureTexts: Seq[String] = {
    val src = Source.fromResource("L1/sections.jsonl")("UTF-8")
    val json = new ObjectMapper()
    try src.getLines().toList.map(line => json.readTree(line).get("text").asText())
    finally src.close()
  }

  behavior of "SentenceSplitter.split"

  it should "reproduce every sentence from its offsets" in {
    fixtureTexts should have length 6
    fixtureTexts.foreach { text =>
      SentenceSplitter.split(text).foreach { s =>
        val piece = text.substring(s.start, s.end)
        piece shouldBe piece.trim
        piece should not be empty
        Character.isWhitespace(piece.head) shouldBe false
        Character.isWhitespace(piece.last) shouldBe false
      }
    }
  }

  it should "split on a period followed by a capital" in {
    sentences("Nausea occurred. Vomiting was rare.") shouldBe Seq("Nausea occurred.", "Vomiting was rare.")
  }

  it should "not split a decimal or section number" in {
    sentences("Doses above 1.5 mg were studied (see 5.1). Rash occurred.") should have length 2
  }

  it should "not split after an abbreviation" in {
    sentences("Infections (e.g. Pneumonia) occurred. Stop the drug.") should have length 2
    sentences("E. coli infection was reported.") should have length 1
    sentences("Made in the U.S. Distributed by Firm.") should have length 1
  }

  it should "split on a line break" in {
    sentences("Headache\nDizziness\nNausea") shouldBe Seq("Headache", "Dizziness", "Nausea")
    sentences("Headache\r\n\r\nDizziness") shouldBe Seq("Headache", "Dizziness")
  }

  it should "keep a semicolon or colon inside one sentence" in {
    sentences("No cases were seen; however, rash occurred.") should have length 1
    sentences("The following occurred: Rash and Nausea.") should have length 1
  }

  it should "return nothing for blank text" in {
    SentenceSplitter.split("  \n ") shouldBe empty
    SentenceSplitter.split("") shouldBe empty
  }

  it should "keep closing characters with the sentence" in {
    sentences("Stop the drug (see 5.1). Rash occurred.") shouldBe Seq(
      "Stop the drug (see 5.1).",
      "Rash occurred."
    )
    sentences("It was called “Sleep-driving.” Stop it.") shouldBe Seq(
      "It was called “Sleep-driving.”",
      "Stop it."
    )
  }

  it should "split before a digit, a parenthesis or a bracket, but not before a lower-case word" in {
    sentences("Rash occurred. 5 patients stopped.") should have length 2
    sentences("Rash occurred. (Rare.)") should have length 2
    sentences("Rash occurred. [See 5.1]") should have length 2
    sentences("Rash occurred. rarely severe.") should have length 1
  }

  it should "split on exclamation and question marks" in {
    sentences("Monitor liver tests! Stop the drug? Yes.") should have length 3
  }

  it should "drop spans with no letter or digit" in {
    sentences("Rash.\n•\n---\nNausea.") shouldBe Seq("Rash.", "Nausea.")
  }

  it should "give ordered, non-overlapping spans within bounds for any string" in {
    val chars = Gen.oneOf(Gen.alphaNumChar, Gen.oneOf(" .!?;:\n\r()[]\"' ”".toSeq))
    val texts = Gen.listOf(chars).map(_.mkString)
    forAll(texts) { text =>
      val spans = SentenceSplitter.split(text)
      spans.foreach { s =>
        s.start should be >= 0
        s.end should be <= text.length
        s.start should be < s.end
      }
      spans.zip(spans.drop(1)).foreach { case (a, b) => a.end should be <= b.start }
    }
    forAll { (text: String) =>
      val spans = SentenceSplitter.split(text)
      spans.zip(spans.drop(1)).foreach { case (a, b) => a.end should be <= b.start }
      spans.foreach(s => (s.start >= 0 && s.end <= text.length && s.start < s.end) shouldBe true)
    }
  }
}
