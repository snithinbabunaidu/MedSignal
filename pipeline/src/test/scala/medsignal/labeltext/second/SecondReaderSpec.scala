package medsignal.labeltext.second

import java.nio.file.{Files, Path}

import medsignal.labeltext.dictionary.ReactionDictionary
import medsignal.labeltext.eval.Item
import medsignal.labeltext.matcher.Trie
import medsignal.raw.labels.LabelSection
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class SecondReaderSpec extends AnyFlatSpec with should.Matchers {

  private val text =
    "The most common adverse reactions were nausea, diarrhea and headache.\n" +
      "No cases of  pancreatitis were observed."

  private val section =
    LabelSection("set", 1, "20240101", "Test", Seq("TESTIN"), isBrand = true, "34084-4", None, text)

  private val terms = Trie.build(
    ReactionDictionary
      .build(Seq("NAUSEA", "DIARRHOEA", "HEADACHE", "PANCREATITIS", "RASH"), Nil, Set.empty, "test")
      .entries
  )

  private val answer =
    """{"passages":[
      |{"quote":"The most common adverse reactions were nausea, diarrhea and headache.","reactions":[
      |{"term":"NAUSEA","negated":false},{"term":"DIARRHOEA","negated":false},{"term":"SORE ELBOW","negated":false}]},
      |{"quote":"No cases of pancreatitis were observed.","reactions":[{"term":"PANCREATITIS","negated":true}]},
      |{"quote":"Rash was reported.","reactions":[{"term":"RASH","negated":false}]}]}""".stripMargin

  private final class Fake(reply: Reply) extends ModelClient {
    var calls = 0
    def ask(request: Request): Reply = {
      calls += 1
      reply
    }
  }

  private def temp(): Path = Files.createTempDirectory("second-reader")

  private def reader(dir: Path, client: ModelClient, limit: Double = 25.0): SecondReader =
    new SecondReader(
      ReaderModel.Sonnet,
      "low",
      () => client,
      new ResponseCache(dir),
      new SpendLedger(dir, limit),
      terms
    )

  "QuoteCheck" should "find a quote that differs only in white space" in {
    val Some((start, end)) = QuoteCheck.find(text, "No cases of pancreatitis\nwere observed."): @unchecked
    text.substring(start, end) shouldBe "No cases of  pancreatitis were observed."
  }

  it should "reject a changed word, a changed case, a partial word and a blank quote" in {
    QuoteCheck.find(text, "No cases of hepatitis were observed.") shouldBe None
    QuoteCheck.find(text, "no cases of pancreatitis") shouldBe None
    QuoteCheck.find(text, "ases of pancreatitis") shouldBe None
    QuoteCheck.find(text, "  \n") shouldBe None
  }

  "The second reader" should "accept only quoted claims that name a FAERS term" in {
    val result = reader(temp(), new Fake(Reply(answer, "end_turn", 1000, 200))).read(section)
    result.accepted.map(a => a.term -> a.negated) shouldBe
      Seq("DIARRHOEA" -> false, "NAUSEA" -> false, "PANCREATITIS" -> true)
    result.accepted.foreach(a => text.substring(a.startOffset, a.endOffset) shouldBe a.passage)
    result.claims shouldBe 5
    result.unsupported.map(_.name) shouldBe Seq("RASH")
    result.unknownNames shouldBe Seq("SORE ELBOW")
    result.costUsd shouldBe (1000 * 2.0 + 200 * 10.0) / 1e6 +- 1e-12
  }

  it should "ask once per section and count the spend once" in {
    val dir = temp()
    val client = new Fake(Reply(answer, "end_turn", 1000, 200))
    reader(dir, client).read(section)
    reader(dir, client).read(section)
    client.calls shouldBe 1
    new SpendLedger(dir, 25.0).spent shouldBe 0.004 +- 1e-12
  }

  it should "ask again when the section text changes" in {
    val dir = temp()
    val client = new Fake(Reply(answer, "end_turn", 1000, 200))
    reader(dir, client).read(section)
    reader(dir, client).read(section.copy(text = text + " Rash."))
    client.calls shouldBe 2
  }

  it should "use nothing of a cut off or refused answer" in {
    val result = reader(temp(), new Fake(Reply(answer, "max_tokens", 1000, 32000))).read(section)
    result.accepted shouldBe empty
    result.failure shouldBe Some("max_tokens")
  }

  it should "send nothing that could pass the limit" in {
    val client = new Fake(Reply(answer, "end_turn", 1000, 200))
    an[OverBudget] should be thrownBy reader(temp(), client, limit = 0.10).read(section)
    client.calls shouldBe 0
  }

  it should "keep the worst case counted when a request fails after it was sent" in {
    val dir = temp()
    val broken = new ModelClient {
      def ask(r: Request): Reply = throw new RuntimeException("connection lost")
    }
    a[RuntimeException] should be thrownBy reader(dir, broken).read(section)
    new SpendLedger(dir, 25.0).spent shouldBe reader(dir, broken).worstCost(section) +- 1e-12
  }

  it should "count nothing for a request the API did not accept" in {
    val dir = temp()
    val refused = new ModelClient {
      def ask(r: Request): Reply = throw new NotBilled(new RuntimeException("401"))
    }
    a[NotBilled] should be thrownBy reader(dir, refused).read(section)
    new SpendLedger(dir, 25.0).spent shouldBe 0.0
  }

  "Comparison" should "count what the model adds to the rules" in {
    def item(term: String) = Item("set", 1, "34084-4", term, negated = false)
    val c = Comparison.of(
      checked = Set(item("A"), item("B"), item("C")),
      rules = Set(item("A"), item("X")),
      model = Set(item("A"), item("B"), item("Y"))
    )
    (c.rulesMissed, c.recovered, c.additions, c.additionsCorrect) shouldBe ((2L, 1L, 2L, 1L))
    c.combined.truePositives shouldBe 2L
    c.combined.falsePositives shouldBe 2L
  }
}
