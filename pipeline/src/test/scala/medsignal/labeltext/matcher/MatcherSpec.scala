package medsignal.labeltext.matcher

import medsignal.labeltext.dictionary.{DictionaryEntry, ReactionDictionary}
import medsignal.labeltext.sentences.LabelSentence
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class MatcherSpec extends AnyFlatSpec with should.Matchers {

  private def trie(terms: Seq[String], synonyms: Seq[(String, String)] = Nil): Trie =
    Trie.build(ReactionDictionary.build(terms, synonyms, Set.empty, "test").entries)

  private def sentence(text: String, start: Int = 0): LabelSentence =
    LabelSentence("set-1", 1, "34084-4", 0, start, start + text.length, text)

  private def terms(t: Trie, text: String): Seq[String] = Matcher.matchSentence(t, sentence(text)).map(_.term)

  private val common = trie(Seq("PANCREATITIS", "HEADACHE", "NAUSEA", "VOMITING", "RASH"))

  behavior of "Matcher"

  it should "match a single-word term" in {
    terms(common, "Pancreatitis has been reported.") shouldBe Seq("PANCREATITIS")
  }

  it should "match plural and case variants" in {
    terms(common, "severe headaches") shouldBe Seq("HEADACHE")
    terms(common, "SEVERE HEADACHES") shouldBe Seq("HEADACHE")
  }

  it should "let the longest match win" in {
    val t = trie(Seq("KIDNEY INJURY", "ACUTE KIDNEY INJURY"))
    terms(t, "acute kidney injury occurred") shouldBe Seq("ACUTE KIDNEY INJURY")
    terms(t, "kidney injury occurred") shouldBe Seq("KIDNEY INJURY")
  }

  it should "match word-order variants" in {
    terms(trie(Seq("BLOOD GLUCOSE INCREASED")), "increased blood glucose") shouldBe Seq(
      "BLOOD GLUCOSE INCREASED"
    )
  }

  it should "match a synonym to its term" in {
    terms(
      trie(Seq("HYPOGLYCAEMIA"), Seq("low blood sugar" -> "HYPOGLYCAEMIA")),
      "Low blood sugar was seen."
    ) shouldBe
      Seq("HYPOGLYCAEMIA")
    terms(trie(Seq("HYPOGLYCAEMIA")), "hypoglycemia occurred") shouldBe Seq("HYPOGLYCAEMIA")
  }

  it should "find every mention in a list, in order" in {
    terms(common, "nausea, vomiting and rash") shouldBe Seq("NAUSEA", "VOMITING", "RASH")
  }

  it should "not match across a partial word" in {
    terms(trie(Seq("RASH")), "crash") shouldBe empty
    terms(trie(Seq("RASH")), "rash-like") shouldBe Seq("RASH")
  }

  it should "give offsets that point at the matched words and the sentence" in {
    val sectionText = ("x" * 39) + " Severe Headaches were reported. Next."
    val text = "Severe Headaches were reported."
    val start = sectionText.indexOf(text)
    start shouldBe 40
    val m = Matcher.matchSentence(common, sentence(text, start)).head
    sectionText.substring(m.matchStart, m.matchEnd) shouldBe "Headaches"
    sectionText.substring(m.sentenceStart, m.sentenceEnd) shouldBe text
    m.sentence shouldBe text
  }

  it should "match a token sequence leftmost-longest without overlap" in {
    val t = Trie.build(
      Seq(
        DictionaryEntry(Seq("A", "B", "C"), "A B C", "faers"),
        DictionaryEntry(Seq("B", "C", "D"), "B C D", "faers"),
        DictionaryEntry(Seq("C"), "C", "faers")
      )
    )
    Matcher.matchTokens(t, Vector("A", "B", "C", "D")) shouldBe Seq(Matcher.TokenMatch(0, 2, "A B C"))
    Matcher.matchTokens(t, Vector("B", "C", "D", "C")) shouldBe Seq(
      Matcher.TokenMatch(0, 2, "B C D"),
      Matcher.TokenMatch(3, 3, "C")
    )
    Matcher.matchTokens(t, Vector.empty) shouldBe empty
  }
}
