package medsignal.signals.shrinkage

import medsignal.common.SparkTestSession
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.signal.{PairTable, Signal}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ShrinkageRankingSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def pair(rxcui: String, term: String, a: Long, b: Long, c: Long, d: Long): PairTable =
    PairTable(rxcui, term, a, b, c, d, seriousCases = 0L)

  private def signal(rxcui: String, term: String, a: Long, rorLower: Double, score: Double): Signal =
    Signal(
      rxcui,
      term,
      a,
      10L,
      10L,
      1000L,
      3.0,
      9.0,
      4.0,
      rorLower,
      9.0,
      0.5,
      0.0,
      score,
      None,
      indicationFlag = false,
      spikeFlag = false,
      "no_label",
      None,
      None,
      None,
      Seq.empty,
      "open"
    )

  behavior of "ShrinkageRanking.byIc025"

  it should "rank a three-case pair with a huge odds ratio below a 300-case pair" in {
    val few = pair("1", "FEW", 3L, 7L, 10L, 980L) // odds ratio 42
    val many = pair("1", "MANY", 300L, 9700L, 1000L, 99000L) // odds ratio 3.06
    val ranked = ShrinkageRanking.byIc025(Seq(few, many).toDS(), 10)
    ranked.map(r => (r.term, r.rank)) shouldBe Seq(("MANY", 1), ("FEW", 2))
    ranked.head.value shouldBe 1.15 +- 0.01
    ranked.last.value shouldBe 0.40 +- 0.01
    ranked.map(_.a) shouldBe Seq(300L, 3L)
  }

  it should "leave out pairs with ic025 at or below zero" in {
    // 5 cases where 4.5 are expected
    val weak = pair("1", "WEAK", 5L, 95L, 445L, 9455L)
    val strong = pair("1", "STRONG", 50L, 50L, 50L, 9850L)
    ShrinkageRanking.byIc025(Seq(weak, strong).toDS(), 10).map(_.term) shouldBe Seq("STRONG")
  }

  it should "leave out pairs with fewer than three cases" in {
    val two = pair("1", "TWO", 2L, 0L, 0L, 100000L)
    val three = pair("1", "THREE", 3L, 0L, 0L, 100000L)
    ShrinkageRanking.byIc025(Seq(two, three).toDS(), 10).map(_.term) shouldBe Seq("THREE")
  }

  it should "break ties by cases, then rxcui, then term" in {
    val signals = Seq(
      signal("2", "B", 5L, 1.0, 7.0),
      signal("1", "B", 5L, 1.0, 7.0),
      signal("1", "A", 5L, 1.0, 7.0),
      signal("3", "Z", 9L, 1.0, 7.0),
      signal("9", "TOP", 3L, 1.0, 8.0)
    ).toDS()
    ShrinkageRanking.byScore(signals, 10).map(r => (r.rxcui, r.term)) shouldBe
      Seq(("9", "TOP"), ("3", "Z"), ("1", "A"), ("1", "B"), ("2", "B"))
  }

  behavior of "ShrinkageRanking.byScore and byRorLower"

  private val signals =
    (1 to 12).map(i => signal("1", f"T$i%02d", 10L + i, rorLower = 20.0 - i, score = i.toDouble)).toDS()

  it should "return at most k rows in descending order" in {
    val ranked = ShrinkageRanking.byScore(signals, 5)
    ranked.map(_.value) shouldBe Seq(12.0, 11.0, 10.0, 9.0, 8.0)
    ranked.map(_.rank) shouldBe Seq(1, 2, 3, 4, 5)
    ShrinkageRanking.byScore(signals, 100) should have length 12
  }

  it should "order by the odds-ratio lower bound, which can differ from the score" in {
    ShrinkageRanking.byRorLower(signals, 3).map(r => (r.term, r.value)) shouldBe
      Seq(("T01", 19.0), ("T02", 18.0), ("T03", 17.0))
  }

  behavior of "ShrinkageRanking.warningPairs"

  it should "expand a class warning to every formulary drug of the class and upper-case the terms" in {
    val formulary = Seq(
      FormularyDrug("11", "drug one", "SGLT2 inhibitor", "test"),
      FormularyDrug("12", "drug two", "SGLT2 inhibitor", "test"),
      FormularyDrug("20", "drug three", "Sleep drug", "test")
    ).toDS()
    val warnings = Seq(
      ("class", "SGLT2 inhibitor", Seq("Diabetic ketoacidosis", " ketoacidosis ")),
      ("drug", "20", Seq("SOMNAMBULISM")),
      ("class", "No such class", Seq("RASH"))
    ).toDF("scope", "target", "terms")
    ShrinkageRanking.warningPairs(warnings, formulary) shouldBe Set(
      ("11", "DIABETIC KETOACIDOSIS"),
      ("11", "KETOACIDOSIS"),
      ("12", "DIABETIC KETOACIDOSIS"),
      ("12", "KETOACIDOSIS"),
      ("20", "SOMNAMBULISM")
    )
  }
}
