package medsignal.api.recall

import io.circe.Codec

/** One recorded step of a recall case. `assessment` is set on `assess` steps only. */
final case class CaseEvent(
    step: String,
    assessment: Option[String],
    note: Option[String],
    user: String,
    at: String
) derives Codec.AsObject

/** What may be recorded next on a recall case, worked out from what is recorded. Pure.
  *
  * A case starts with an assessment. Closing it ends it; assessing again reopens it. Nothing is ever changed
  * or removed.
  */
object CaseRules:

  val Assess = "assess"
  val Pull = "pull"
  val Notify = "notify"
  val Return = "return"
  val Replace = "replace"
  val Close = "close"

  val AffectsUs = "affects_us"
  val NotUs = "not_us"
  val CannotTell = "cannot_tell"

  val Steps: List[String] = List(Assess, Pull, Notify, Return, Replace, Close)
  val Assessments: List[String] = List(AffectsUs, NotUs, CannotTell)

  /** The latest assessment. */
  def assessment(events: Seq[CaseEvent]): Option[String] =
    events.reverseIterator.collectFirst { case CaseEvent(Assess, Some(a), _, _, _) => a }

  /** True when the last thing that opened or closed the case closed it. */
  def closed(events: Seq[CaseEvent]): Boolean =
    events.reverseIterator.map(_.step).find(s => s == Close || s == Assess).contains(Close)

  def allowed(events: Seq[CaseEvent]): List[String] =
    if events.isEmpty || closed(events) then List(Assess)
    else if assessment(events).contains(NotUs) then List(Assess, Close)
    else Steps

  /** Closing says why when the recall may concern the site and no stock is recorded as pulled. */
  def closeNeedsNote(events: Seq[CaseEvent]): Boolean =
    !assessment(events).contains(NotUs) && !events.exists(_.step == Pull)

  /** Why a step cannot be recorded, if it cannot. */
  def refusal(
      events: Seq[CaseEvent],
      step: String,
      assessed: Option[String],
      note: Option[String]
  ): Option[String] =
    if !Steps.contains(step) then Some(s"step must be one of ${Steps.mkString(", ")}")
    else if !allowed(events).contains(step) then
      Some(s"'$step' cannot be recorded now: ${allowed(events).mkString(" or ")} can")
    else if step == Assess && !assessed.exists(Assessments.contains) then
      Some(s"assessment must be one of ${Assessments.mkString(", ")}")
    else if step != Assess && assessed.isDefined then Some("only an assess step has an assessment")
    else if step == Close && note.isEmpty && closeNeedsNote(events) then
      Some("say in the note why the case is closed with nothing recorded as pulled")
    else None
