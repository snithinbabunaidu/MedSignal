package medsignal.advanced.interactioncheck

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class InteractionValidationSpec extends AnyFlatSpec with should.Matchers with V5Fixture {

  private def one(x: String, y: String): InteractionCheck =
    InteractionValidation.check("top", Seq((x, y)), text, formulary).head

  behavior of "InteractionValidation"

  it should "keep only the interactions section of each drug's current reference version" in {
    text.keySet shouldBe Set(drugA, drugB, warfarin)
    text(drugA) should include("Warfarin increases bleeding")
    text(drugA) should not include "No clinically relevant"
    text(warfarin) should not include "Drugdelta" // the brand label is not the reference
  }

  it should "use the current version when the reference setId has several versions" in {
    one(drugA, warfarin).aMentionsB shouldBe true
    one(drugA, warfarin).evidence shouldBe Some("Concomitant use with Warfarin increases bleeding risk.")
  }

  it should "confirm a pair when A's label names B" in {
    val r = one(drugA, warfarin)
    (r.checkable, r.confirmed, r.bMentionsA) shouldBe ((true, true, false))
    (r.nameA, r.nameB) shouldBe (("drugalpha", "warfarin"))
  }

  it should "confirm a pair when only B's label names A" in {
    val r = one(drugB, warfarin)
    (r.aMentionsB, r.bMentionsA, r.confirmed) shouldBe ((false, true, true))
    r.evidence shouldBe Some("Drugbeta may raise the INR.")
  }

  it should "count a pair with one section and no mention as checkable and unconfirmed" in {
    val r = one(drugB, drugC)
    (r.checkable, r.confirmed, r.classMention, r.evidence) shouldBe ((true, false, false, None))
  }

  it should "not count a pair where neither drug has a section as checkable" in {
    one(drugC, drugD).checkable shouldBe false
  }

  it should "record a class mention without confirming the pair" in {
    val r = one(drugC, warfarin)
    (r.checkable, r.classMention, r.confirmed) shouldBe ((true, true, false))
  }

  it should "leave pairs that are not checkable out of the rate" in {
    val rows = InteractionValidation.check(
      "top",
      Seq((drugA, warfarin), (drugB, drugC), (drugC, drugD), (drugC, warfarin)),
      text,
      formulary
    )
    InteractionValidation.summary("top", rows) shouldBe
      CheckSummary(
        "top",
        pairs = 4,
        checkable = 3,
        confirmed = 1,
        rate = Some(1.0 / 3),
        classOrNameRate = Some(2.0 / 3)
      )
    InteractionValidation.summary("top", rows.filter(!_.checkable)).rate shouldBe None
  }

  it should "report the ratio as undefined when the random rate is zero" in {
    val top = CheckSummary("top", 50, 40, 20, Some(0.5), Some(0.6))
    val zero = CheckSummary("random_formulary", 1000, 300, 0, Some(0.0), Some(0.1))
    InteractionValidation.ratio(top, zero) shouldBe Left(
      "undefined (0 of 300 random_formulary pairs confirmed)"
    )
    InteractionValidation
      .ratio(top, zero.copy(confirmed = 30, rate = Some(0.1)))
      .map(r => math.round(r * 100)) shouldBe
      Right(500L)
  }

  it should "give the Wilson interval for 10 of 50" in {
    val w = InteractionValidation.wilson(10, 50).get
    w.rate shouldBe 0.2
    w.low shouldBe 0.1124 +- 0.0005
    w.high shouldBe 0.3304 +- 0.0005
    InteractionValidation.wilson(0, 0) shouldBe None
  }
}
