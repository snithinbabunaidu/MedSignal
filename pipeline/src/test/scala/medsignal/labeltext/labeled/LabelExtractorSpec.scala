package medsignal.labeltext.labeled

import medsignal.common.SparkTestSession
import medsignal.labeltext.dictionary.ReactionDictionary
import medsignal.labeltext.matcher.Trie
import medsignal.labeltext.sentences.Sentences
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class LabelExtractorSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private lazy val rows: Array[LabeledReaction] = {
    val sections = L5Fixture.sections(resource)
    val (selected, rejects) = Sentences.select(sections, L5Fixture.versions(resource), "run-1")
    rejects.count() shouldBe 0L
    val terms = L5Fixture.reactions(resource).map(_.term).collect().toSeq
    val dictionary =
      ReactionDictionary.build(terms, Seq("low blood sugar" -> "HYPOGLYCAEMIA"), Set.empty, "t")
    val trie = spark.sparkContext.broadcast(Trie.build(dictionary.entries))
    LabelExtractor.choose(LabelExtractor.mentions(selected, trie), "e1").collect()
  }

  private def row(setId: String, term: String): LabeledReaction =
    rows.find(r => r.setId == setId && r.term == term).getOrElse(fail(s"no row for $setId $term"))

  behavior of "LabelExtractor"

  it should "reproduce the passage exactly from the offsets for every row" in {
    val texts = L5Fixture.sections(resource).collect().map(s => (s.setId, s.version, s.loinc) -> s.text).toMap
    rows should not be empty
    rows.foreach(r =>
      texts((r.setId, r.version, r.loinc)).substring(r.startOffset, r.endOffset) shouldBe r.passage
    )
  }

  it should "mark 'No cases of pancreatitis were observed' as negated" in {
    val r = row("set-a", "PANCREATITIS")
    r.negated shouldBe true
    r.passage shouldBe "No cases of pancreatitis were observed."
  }

  it should "let a non-negated mention beat a negated one" in {
    val r = row("set-a", "HYPOGLYCAEMIA")
    r.negated shouldBe false
    r.passage shouldBe "Low blood sugar occurred when used with insulin."
  }

  it should "pick the boxed warning by section priority" in {
    val r = row("set-a", "LACTIC ACIDOSIS")
    r.loinc shouldBe "34066-1"
    r.passage shouldBe "WARNING: LACTIC ACIDOSIS"
  }

  it should "give one row per label version and term, tagged with the extractor version" in {
    rows.map(r => (r.setId, r.version, r.term)).distinct should have length rows.length.toLong
    rows.map(_.extractorVersion).toSet shouldBe Set("e1")
    rows.map(r => (r.setId, r.term)).toSet shouldBe Set(
      ("set-a", "LACTIC ACIDOSIS"),
      ("set-a", "DIARRHOEA"),
      ("set-a", "NAUSEA"),
      ("set-a", "PANCREATITIS"),
      ("set-a", "HYPOGLYCAEMIA"),
      ("set-b", "KETOACIDOSIS"),
      ("set-b", "URINARY TRACT INFECTION"),
      ("set-c", "RASH")
    )
  }
}
