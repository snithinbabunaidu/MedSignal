package medsignal.api.recall

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class CaseRulesSpec extends AnyFlatSpec with Matchers:

  import CaseRules.*

  private def event(step: String, assessed: Option[String] = None) =
    CaseEvent(step, assessed, None, "zb", "2026-01-01T00:00")

  private def assessed(a: String) = event(Assess, Some(a))

  behavior of "a recall case"

  it should "start with an assessment" in {
    allowed(Nil) shouldBe List(Assess)
    refusal(Nil, Pull, None, None) shouldBe defined
    refusal(Nil, Assess, None, None) shouldBe defined
    refusal(Nil, Assess, Some(AffectsUs), None) shouldBe None
  }

  it should "offer only reassessing and closing when it is not us" in {
    allowed(List(assessed(NotUs))) shouldBe List(Assess, Close)
    refusal(List(assessed(NotUs)), Close, None, None) shouldBe None
  }

  it should "want a note to close an affected case with nothing pulled" in {
    val events = List(assessed(AffectsUs))
    refusal(events, Close, None, None) shouldBe defined
    refusal(events, Close, None, Some("none on the shelf")) shouldBe None
    refusal(events :+ event(Pull), Close, None, None) shouldBe None
  }

  it should "be closed until assessed again" in {
    val done = List(assessed(CannotTell), event(Pull), event(Close))
    closed(done) shouldBe true
    allowed(done) shouldBe List(Assess)
    closed(done :+ assessed(AffectsUs)) shouldBe false
    assessment(done :+ assessed(AffectsUs)) shouldBe Some(AffectsUs)
  }

  it should "take an assessment on an assess step only" in {
    refusal(List(assessed(AffectsUs)), Pull, Some(NotUs), None) shouldBe defined
  }
