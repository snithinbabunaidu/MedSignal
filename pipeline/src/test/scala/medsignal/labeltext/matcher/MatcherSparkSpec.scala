package medsignal.labeltext.matcher

import medsignal.common.SparkTestSession
import medsignal.labeltext.dictionary.ReactionDictionary
import medsignal.labeltext.sentences.LabelSentence
import org.apache.spark.sql.{Dataset, Encoders}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class MatcherSparkSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def sentences: Dataset[LabelSentence] =
    spark.read
      .schema(Encoders.product[LabelSentence].schema)
      .json(resource("L3/sentences.jsonl"))
      .as[LabelSentence]

  private val dictionary = ReactionDictionary.build(
    Seq(
      "PANCREATITIS",
      "NAUSEA",
      "VOMITING",
      "RASH",
      "HEADACHE",
      "KIDNEY INJURY",
      "ACUTE KIDNEY INJURY",
      "BLOOD GLUCOSE INCREASED",
      "HYPOGLYCAEMIA",
      "RENAL FAILURE",
      "HEPATITIS",
      "STEVENS-JOHNSON SYNDROME"
    ),
    Seq("low blood sugar" -> "HYPOGLYCAEMIA"),
    Set.empty,
    "test"
  )

  behavior of "Matcher.run"

  it should "run with a broadcast trie over two partitions" in {
    val trie = Trie.build(dictionary.entries)
    val shared = spark.sparkContext.broadcast(trie)
    val out = Matcher.run(sentences.repartition(2), shared).collect()
    val expected = sentences.collect().flatMap(Matcher.matchSentence(trie, _))
    out.length shouldBe expected.length
    out.toSet shouldBe expected.toSet
    out.map(_.term).toSet shouldBe Set(
      "PANCREATITIS",
      "NAUSEA",
      "VOMITING",
      "RASH",
      "HEADACHE",
      "ACUTE KIDNEY INJURY",
      "BLOOD GLUCOSE INCREASED",
      "HYPOGLYCAEMIA",
      "RENAL FAILURE",
      "HEPATITIS",
      "STEVENS-JOHNSON SYNDROME"
    )
    out.length shouldBe 11
  }
}
