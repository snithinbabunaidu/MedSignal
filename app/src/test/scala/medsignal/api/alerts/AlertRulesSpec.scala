package medsignal.api.alerts

import java.time.LocalDateTime

import medsignal.api.impact.Answer
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class AlertRulesSpec extends AnyFlatSpec with should.Matchers:

  private val now = LocalDateTime.parse("2027-01-01T08:00:00")

  behavior of "the alert rules"

  it should "give due hours by class, unclassified as Class III" in {
    List("Class I", "Class II", "Class III", "Not Yet Classified").map(AlertRules.DefaultDue.of) shouldBe
      List(4, 24, 72, 72)
  }

  it should "work out the state from the steps and the due time" in {
    AlertRules.state(Nil, now.plusHours(1), now) shouldBe "open"
    AlertRules.state(Nil, now, now) shouldBe "overdue"
    AlertRules.state(List("escalated", "acknowledged"), now, now) shouldBe "acknowledged"
    AlertRules.state(List("acknowledged", "resolved"), now, now) shouldBe "resolved"
  }

  it should "wait twice as long after each failure and stop after the last" in {
    AlertRules.nextAttempt(1, now) shouldBe Some(now.plusMinutes(5))
    AlertRules.nextAttempt(3, now) shouldBe Some(now.plusMinutes(20))
    AlertRules.nextAttempt(AlertRules.MaxAttempts, now) shouldBe None
  }

  it should "know FDA's words for a closed recall" in {
    AlertRules.recallClosed("Terminated") shouldBe true
    AlertRules.recallClosed("Ongoing") shouldBe false
  }

  it should "never call a backlog safe" in {
    val text = AlertRules.backlogDetail(Nil)
    text should include("cannot tell about")
    text.toLowerCase should not include "safe"
    Payloads.answerText(Some(Answer.NoMatch.text)) shouldBe "no match found"
  }
