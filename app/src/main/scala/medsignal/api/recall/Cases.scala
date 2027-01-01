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
  * or removed. A `note` can be added to any case that has started. `ask` records that units were asked to
  * pull; only asking them writes it.
  */
object CaseRules:

  val Assess = "assess"
  val Pull = "pull"
  val Notify = "notify"
  val Return = "return"
  val Replace = "replace"
  val Close = "close"
  val Ask = "ask"
  val Note = "note"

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

  /** The steps since the case was last closed. */
  def sinceClosed(events: Seq[CaseEvent]): Seq[CaseEvent] =
    events.drop(events.lastIndexWhere(_.step == Close) + 1)

  /** True when stock found now should be recorded as a `pull` step: the case is open, may concern the site
    * and has none since it was last closed.
    */
  def awaitsPull(events: Seq[CaseEvent]): Boolean =
    events.nonEmpty && !closed(events) && !assessment(events).contains(NotUs) &&
      !sinceClosed(events).exists(_.step == Pull)

  def allowed(events: Seq[CaseEvent]): List[String] =
    if events.isEmpty || closed(events) then List(Assess)
    else if assessment(events).contains(NotUs) then List(Assess, Close)
    else Steps

  /** Closing says why when units are still waiting, or when the recall may concern the site and no stock is
    * recorded as pulled.
    */
  def closeNeedsNote(events: Seq[CaseEvent], waiting: Int = 0): Boolean =
    waiting > 0 || !assessment(events).contains(NotUs) && !events.exists(_.step == Pull)

  /** Why a step cannot be recorded, if it cannot. */
  def refusal(
      events: Seq[CaseEvent],
      step: String,
      assessed: Option[String],
      note: Option[String],
      waiting: Int = 0
  ): Option[String] =
    if step == Note then
      if events.isEmpty then Some("assess the recall first: a note belongs to a case")
      else if assessed.isDefined then Some("only an assess step has an assessment")
      else Option.when(note.isEmpty)("the note is empty")
    else if !Steps.contains(step) then Some(s"step must be one of ${(Steps :+ Note).mkString(", ")}")
    else if !allowed(events).contains(step) then
      Some(s"'$step' cannot be recorded now: ${allowed(events).mkString(" or ")} can")
    else if step == Assess && !assessed.exists(Assessments.contains) then
      Some(s"assessment must be one of ${Assessments.mkString(", ")}")
    else if step != Assess && assessed.isDefined then Some("only an assess step has an assessment")
    else if step == Close && note.isEmpty && waiting > 0 then
      Some(s"say in the note why the case is closed while $waiting ${
          if waiting == 1 then "unit has" else "units have"
        } not confirmed")
    else if step == Close && note.isEmpty && closeNeedsNote(events) then
      Some("say in the note why the case is closed with nothing recorded as pulled")
    else None
