package medsignal.labeltext.matcher

import medsignal.labeltext.dictionary.{DictionaryLoader, ReactionDictionary}
import medsignal.labeltext.sentences.LabelSentence
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RefinementSpec extends AnyFlatSpec with should.Matchers {

  private val vocabulary = Seq(
    "NAUSEA",
    "HEADACHE",
    "ASTHMA",
    "EPILEPSY",
    "COUGH",
    "SINUS PAIN",
    "PAIN",
    "NERVOUS SYSTEM DISORDER",
    "INFECTION",
    "MYASTHENIA GRAVIS",
    "MUSCULAR WEAKNESS",
    "SEIZURE",
    "ALANINE AMINOTRANSFERASE",
    "ALANINE AMINOTRANSFERASE INCREASED",
    "ASPARTATE AMINOTRANSFERASE",
    "ASPARTATE AMINOTRANSFERASE INCREASED",
    "BLOOD CREATININE",
    "BLOOD CREATININE INCREASED",
    "HAEMOGLOBIN",
    "HAEMOGLOBIN DECREASED",
    "WEIGHT",
    "WEIGHT INCREASED",
    "WEIGHT DECREASED",
    "PROTHROMBIN TIME",
    "PROTHROMBIN TIME PROLONGED",
    "ADVERSE EVENT",
    "SINUSITIS"
  )

  private val trie = Trie.build(
    ReactionDictionary.build(vocabulary, Nil, DictionaryLoader.stopTerms(), "test").entries
  )

  private def terms(text: String): Seq[String] =
    Matcher.matchSentence(trie, LabelSentence("set-1", 1, "34084-4", 0, 0, text.length, text)).map(_.term)

  behavior of "the stop list"

  it should "not read the words of the section as reactions" in {
    terms("The following adverse events were reported: nausea.") shouldBe Seq("NAUSEA")
  }

  behavior of "class headings"

  it should "take no reaction from a class heading" in {
    terms("Nervous system disorders: headache") shouldBe Seq("HEADACHE")
    terms("Infections and Infestations") shouldBe empty
  }

  it should "keep the same words outside a heading" in {
    terms("Serious infection has occurred.") shouldBe Seq("INFECTION")
  }

  behavior of "measurement direction"

  it should "give each measurement of a list its direction" in {
    terms("Increased ALT and AST were reported.") shouldBe Seq(
      "ALANINE AMINOTRANSFERASE INCREASED",
      "ASPARTATE AMINOTRANSFERASE INCREASED"
    )
  }

  it should "read a direction that follows the measurement" in {
    terms("Serum creatinine levels were increased.") shouldBe Seq("BLOOD CREATININE INCREASED")
    terms("Prolongation of prothrombin time") shouldBe Seq("PROTHROMBIN TIME PROLONGED")
  }

  it should "read a decrease, and weight loss and gain" in {
    terms("Decrease in hemoglobin was seen.") shouldBe Seq("HAEMOGLOBIN DECREASED")
    terms("Weight loss and weight gain") shouldBe Seq("WEIGHT DECREASED", "WEIGHT INCREASED")
  }

  it should "drop a measurement that has no direction" in {
    terms("ALT was measured at each visit.") shouldBe empty
    terms("Mean hemoglobin and weight were recorded.") shouldBe empty
  }

  it should "not carry a direction across a sentence colon" in {
    terms("Increased appetite: weight was recorded.") shouldBe empty
  }

  behavior of "clause punctuation"

  it should "not reorder words from two list items into a term" in {
    terms("pharyngeal pain, sinus congestion") shouldBe Seq("PAIN")
  }

  behavior of "population and indication"

  it should "drop the condition of the treated population" in {
    terms("In patients with asthma, cough was common.") shouldBe Seq("COUGH")
    terms("For the treatment of moderate to severe asthma.") shouldBe empty
    terms("Weakness may worsen in persons with myasthenia gravis.") shouldBe empty
  }

  it should "drop conditions joined to a dropped one" in {
    terms("Patients with asthma or epilepsy were excluded.") shouldBe empty
  }

  it should "keep a reaction after the comma that closes the description" in {
    terms("In patients with asthma, nausea occurred.") shouldBe Seq("NAUSEA")
  }

  behavior of "comparator, definitions and indication pointers"

  it should "drop reactions seen as often with placebo" in {
    terms("Reactions equally or more frequent in the placebo group included nausea.") shouldBe empty
    terms("Nausea occurred more often with drug than with placebo.") shouldBe Seq("NAUSEA")
  }

  it should "drop the events that define another" in {
    terms("Severe events were defined as those with seizure.") shouldBe empty
    terms("Seizure occurred; severity was defined as usual.") shouldBe Seq("SEIZURE")
  }

  it should "drop a line that points to the indications" in {
    terms("Acute sinusitis [see Indications and Usage (1.12)]") shouldBe empty
  }
}
