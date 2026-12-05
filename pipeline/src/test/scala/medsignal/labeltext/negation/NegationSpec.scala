package medsignal.labeltext.negation

import scala.io.Source

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class NegationSpec extends AnyFlatSpec with should.Matchers {

  private def explain(sentence: String, mention: String): Option[NegationHit] = {
    val start = sentence.indexOf(mention)
    require(start >= 0, s"'$mention' is not in '$sentence'")
    Negation.explain(sentence, start, start + mention.length)
  }

  private def negated(sentence: String, mention: String): Boolean = explain(sentence, mention).isDefined

  behavior of "Negation"

  it should "negate after 'no cases of'" in {
    explain("No cases of pancreatitis were observed.", "pancreatitis") shouldBe Some(
      NegationHit("no cases of", "pre")
    )
  }

  it should "negate a list after one trigger" in {
    val s = "No reports of hepatitis, pancreatitis or renal failure."
    Seq("hepatitis", "pancreatitis", "renal failure").foreach(m => negated(s, m) shouldBe true)
  }

  it should "negate before 'was not observed'" in {
    explain("Hepatotoxicity was not observed in clinical trials.", "Hepatotoxicity") shouldBe Some(
      NegationHit("was not observed", "post")
    )
  }

  it should "negate with 'not associated with'" in {
    explain("Montelukast was not associated with pancreatitis.", "pancreatitis").map(_.trigger) shouldBe Some(
      "was not associated with"
    )
  }

  it should "negate with 'did not occur'" in {
    explain("Seizures did not occur in any patient.", "Seizures").map(_.kind) shouldBe Some("post")
  }

  it should "end the scope at a terminator" in {
    val s = "No cases of pancreatitis were observed, but nausea was common."
    negated(s, "pancreatitis") shouldBe true
    negated(s, "nausea") shouldBe false
  }

  it should "end the scope at a semicolon" in {
    val s = "Rash was not reported; headache occurred in 5% of patients."
    negated(s, "Rash") shouldBe true
    negated(s, "headache") shouldBe false
  }

  it should "end a post-trigger scope backwards at 'however'" in {
    val s = "Dizziness occurred; however, syncope was not observed."
    negated(s, "syncope") shouldBe true
    negated(s, "Dizziness") shouldBe false
  }

  it should "limit the scope with the window" in {
    negated(
      "No dose adjustment is needed in patients with renal impairment.",
      "renal impairment"
    ) shouldBe false
    negated("No patient in the large trial had a stroke.", "stroke") shouldBe false
    negated("No patient in the trial had a stroke.", "stroke") shouldBe true
  }

  it should "not negate after a pseudo-trigger" in {
    negated("There was no increase in the incidence of nausea.", "nausea") shouldBe false
  }

  it should "not negate a plain mention" in {
    negated("Pancreatitis has been reported.", "Pancreatitis") shouldBe false
  }

  it should "ignore a trigger inside the mention" in {
    negated("No adverse event was reported.", "No adverse event") shouldBe false
    negated("No adverse event was not observed.", "No adverse event") shouldBe true
  }

  it should "pick the nearest trigger, pre before post on a tie" in {
    explain("No rash was not observed.", "rash") shouldBe Some(NegationHit("no", "pre"))
    explain("No cases of severe rash was not observed.", "rash") shouldBe Some(
      NegationHit("was not observed", "post")
    )
  }

  it should "not negate when the offsets cover no word" in {
    Negation.explain("No rash.", 2, 3) shouldBe None
    Negation.isNegated("", 0, 0) shouldBe false
  }

  it should "give the expected value for every row of the case table" in {
    val src = Source.fromResource("L4/negation_cases.tsv")("UTF-8")
    val rows =
      try src.getLines().drop(1).filter(_.trim.nonEmpty).map(_.split('\t')).toList
      finally src.close()
    rows.length should be >= 40
    rows.foreach { case Array(sentence, mention, expected) =>
      withClue(s"[$sentence] / [$mention]: ") {
        negated(sentence, mention) shouldBe expected.toBoolean
      }
    }
  }
}
