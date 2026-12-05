package medsignal.labeltext.dictionary

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ReactionDictionarySpec extends AnyFlatSpec with should.Matchers {

  import ReactionDictionary.{Faers, Permutation, Synonym}

  private def build(
      terms: Seq[String],
      synonyms: Seq[(String, String)] = Nil,
      stop: Set[String] = Set.empty
  ) =
    ReactionDictionary.build(terms, synonyms, stop, "d1-test")

  private def keysOf(d: ReactionDictionary, term: String): Set[Seq[String]] =
    d.entries.filter(_.term == term).map(_.key).toSet

  behavior of "ReactionDictionary.build"

  it should "add permutations for two-word terms" in {
    val d = build(Seq("RENAL FAILURE"))
    keysOf(d, "RENAL FAILURE") shouldBe Set(Seq("RENAL", "FAILUR"), Seq("FAILUR", "RENAL"))
    d.entries.map(_.source).toSet shouldBe Set(Faers, Permutation)
  }

  it should "add every other order for three-word terms" in {
    keysOf(build(Seq("BLOOD GLUCOSE INCREASED")), "BLOOD GLUCOSE INCREASED") should have size 6
  }

  it should "move the last token forward for long terms" in {
    val d = build(Seq("DRUG REACTION WITH EOSINOPHILIA"))
    keysOf(d, "DRUG REACTION WITH EOSINOPHILIA") shouldBe Set(
      Seq("DRUG", "REACTION", "WITH", "EOSINOPHILIA"),
      Seq("EOSINOPHILIA", "DRUG", "REACTION", "WITH")
    )
  }

  it should "let a synonym win a collision" in {
    val d = build(Seq("HYPOGLYCAEMIA", "LOW BLOOD SUGAR"), Seq("low blood sugar" -> "HYPOGLYCAEMIA"))
    d.entries.filter(_.key == Seq("LOW", "BLOOD", "SUGAR")).map(e => (e.term, e.source)) shouldBe Seq(
      ("HYPOGLYCAEMIA", Synonym)
    )
    ReactionDictionary
      .buildCounted(
        Seq("HYPOGLYCAEMIA", "LOW BLOOD SUGAR"),
        Seq("low blood sugar" -> "HYPOGLYCAEMIA"),
        Set.empty,
        "v"
      )
      .collisions shouldBe 1
  }

  it should "let a FAERS term beat a permutation, and break ties alphabetically" in {
    val d = build(Seq("FAILURE RENAL", "RENAL FAILURE"))
    d.entries.filter(_.key == Seq("FAILUR", "RENAL")).map(e => (e.term, e.source)) shouldBe Seq(
      ("FAILURE RENAL", Faers)
    )
    val tie = build(Seq("HEADACHES", "HEADACHE"))
    tie.entries.map(_.term) shouldBe Seq("HEADACHE")
  }

  it should "drop stop terms and too-short terms" in {
    val built = ReactionDictionary.buildCounted(
      Seq("DRUG INEFFECTIVE", "PO", "--", "NAUSEA"),
      Nil,
      Set("DRUG INEFFECTIVE"),
      "v"
    )
    built.dictionary.entries.map(_.term).toSet shouldBe Set("NAUSEA")
    built.dropped.toSet shouldBe Set("PO", "--")
  }

  it should "keep one entry per key" in {
    val d = build(Seq("RENAL FAILURE", "FAILURE RENAL", "NAUSEA"), Seq("feeling sick" -> "NAUSEA"))
    d.entries.map(_.key).distinct should have length d.entries.length.toLong
  }

  it should "give a stable content hash" in {
    val a = build(Seq("NAUSEA", "RENAL FAILURE", "RASH"), Seq("feeling sick" -> "NAUSEA"))
    val b = build(Seq("RASH", "RENAL FAILURE", "NAUSEA", "RASH"), Seq("feeling sick" -> "NAUSEA"))
    a.contentHash shouldBe b.contentHash
    a.contentHash should have length 8
    build(Seq("NAUSEA")).contentHash should not be a.contentHash
  }
}
