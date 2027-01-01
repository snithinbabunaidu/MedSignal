package medsignal.api.pulls

import java.time.LocalDateTime

import medsignal.api.recall.{CaseEvent, CaseRules}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PullRulesSpec extends AnyFlatSpec with Matchers:

  import PullRules.*

  private val due = LocalDateTime.parse("2026-03-01T12:00:00")

  private def event(step: String, quantity: Option[Int] = None) =
    PullEvent(step, quantity, None, "ab", "2026-03-01T10:00:00")

  private def task(id: Long, unit: String, state: String, quantity: Option[Int] = None) =
    PullTask(
      id,
      "D-1",
      unit,
      unit,
      "zb",
      "2026-03-01T08:00:00",
      due.toString,
      None,
      state,
      quantity,
      None,
      Some("ab"),
      Some("2026-03-01T10:00:00"),
      Nil
    )

  private def case_(step: String, assessed: Option[String] = None, at: String = "2026-03-01T11:00:00") =
    CaseEvent(step, assessed, None, "zb", at)

  behavior of "a pull task"

  it should "wait until due, then be overdue" in {
    state(Nil, due, due) shouldBe Waiting
    state(Nil, due, due.plusSeconds(1)) shouldBe Overdue
  }

  it should "be confirmed or cancelled however late, and a cancellation ends a confirmation" in {
    val late = due.plusDays(1)
    state(List(event(Confirmed, Some(0))), due, late) shouldBe Confirmed
    state(List(event(Confirmed, Some(2)), event(Cancelled)), due, late) shouldBe Cancelled
  }

  it should "count each unit once, leaving out cancelled requests" in {
    val tasks = List(
      task(1, "icu", Cancelled),
      task(2, "icu", Confirmed, Some(3)),
      task(3, "ed", Waiting),
      task(4, "or", Overdue),
      task(5, "lab", Cancelled),
      task(6, "nicu", Confirmed, Some(0))
    )
    summary(tasks) shouldBe PullSummary(4, 2, 2, 1, 1, 3L)
  }

  it should "let a unit be asked again after a cancellation or a reopened case only" in {
    val confirmed = task(1, "icu", Confirmed, Some(1))
    askable(None, None) shouldBe true
    askable(Some(task(1, "icu", Cancelled)), None) shouldBe true
    askable(Some(task(1, "icu", Waiting)), Some("2026-03-02T00:00")) shouldBe false
    askable(Some(confirmed), None) shouldBe false
    askable(Some(confirmed), Some("2026-03-02T00:00")) shouldBe true
    askable(Some(confirmed), Some("2026-03-01T09:00")) shouldBe false
  }

  it should "only be asked on an open case that may concern the site" in {
    val affects = case_(CaseRules.Assess, Some(CaseRules.AffectsUs))
    askRefusal(Nil) shouldBe defined
    askRefusal(List(affects)) shouldBe None
    askRefusal(List(case_(CaseRules.Assess, Some(CaseRules.CannotTell)))) shouldBe None
    askRefusal(List(case_(CaseRules.Assess, Some(CaseRules.NotUs)))) shouldBe defined
    askRefusal(List(affects, case_(CaseRules.Close))) shouldBe defined
  }

  behavior of "the case rules with units"

  private val affected = List(case_(CaseRules.Assess, Some(CaseRules.AffectsUs)))

  it should "want a note to close while units are waiting, even with stock pulled" in {
    val events = affected :+ case_(CaseRules.Pull)
    CaseRules.closeNeedsNote(events) shouldBe false
    CaseRules.closeNeedsNote(events, waiting = 2) shouldBe true
    CaseRules.refusal(events, CaseRules.Close, None, None, 2).get should include("2 units have")
    CaseRules.refusal(events, CaseRules.Close, None, Some("why"), 2) shouldBe None
  }

  it should "take a note on a started case, closed or not, and never an ask by hand" in {
    CaseRules.refusal(Nil, CaseRules.Note, None, Some("x")) shouldBe defined
    CaseRules.refusal(affected, CaseRules.Note, None, None) shouldBe defined
    CaseRules.refusal(affected :+ case_(CaseRules.Close), CaseRules.Note, None, Some("x")) shouldBe None
    CaseRules.refusal(affected, CaseRules.Ask, None, Some("x")) shouldBe defined
  }

  it should "record a pull once for each time the case is open" in {
    CaseRules.awaitsPull(affected) shouldBe true
    CaseRules.awaitsPull(affected :+ case_(CaseRules.Pull)) shouldBe false
    CaseRules.awaitsPull(affected :+ case_(CaseRules.Close)) shouldBe false
    val again = affected ++ List(case_(CaseRules.Pull), case_(CaseRules.Close)) ++ affected
    CaseRules.awaitsPull(again) shouldBe true
    CaseRules.awaitsPull(Nil) shouldBe false
  }
