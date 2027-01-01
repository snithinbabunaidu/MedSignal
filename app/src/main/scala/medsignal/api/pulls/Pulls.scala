package medsignal.api.pulls

import java.time.LocalDateTime

import io.circe.Codec
import medsignal.api.recall.{CaseEvent, CaseRules}

/** A place that holds stock: a ward, a theatre, the main pharmacy. `active` units can be asked. */
final case class HospitalUnit(unitId: String, name: String, active: Boolean) derives Codec.AsObject

/** What was recorded on a pull task. `quantity` is set on `confirmed` only; `note` on `cancelled` is the
  * reason.
  */
final case class PullEvent(
    step: String,
    quantity: Option[Int],
    note: Option[String],
    user: String,
    at: String
) derives Codec.AsObject

/** One request to one unit, with its state worked out from its events. Times are UTC.
  *
  * `askNote` is what the pharmacist wrote when asking. `quantity`, `note`, `doneBy` and `doneAt` come from
  * the confirmation or the cancellation.
  */
final case class PullTask(
    taskId: Long,
    recallNumber: String,
    unitId: String,
    unitName: String,
    askedBy: String,
    askedAt: String,
    dueAt: String,
    askNote: Option[String],
    state: String,
    quantity: Option[Int],
    note: Option[String],
    doneBy: Option[String],
    doneAt: Option[String],
    events: List[PullEvent]
) derives Codec.AsObject

/** Where the units of a recall stand. `total` leaves out cancelled requests, `waiting` includes the
  * `overdue`, and `removed` is the quantity of every confirmation that has not been cancelled.
  */
final case class PullSummary(
    total: Int,
    confirmed: Int,
    waiting: Int,
    overdue: Int,
    cancelled: Int,
    removed: Long
) derives Codec.AsObject

/** The rules of pull tasks. Pure. */
object PullRules:

  val Waiting = "waiting"
  val Overdue = "overdue"
  val Confirmed = "confirmed"
  val Cancelled = "cancelled"

  val MaxQuantity: Int = 1000000
  val DefaultDueHours: Int = 24
  val MaxDueHours: Int = 720
  val MaxUnitName: Int = 80

  /** A cancellation ends a task even after a confirmation: that is how a wrong count is withdrawn. */
  def state(events: Seq[PullEvent], dueAt: LocalDateTime, now: LocalDateTime): String =
    if events.exists(_.step == Cancelled) then Cancelled
    else if events.exists(_.step == Confirmed) then Confirmed
    else if now.isAfter(dueAt) then Overdue
    else Waiting

  def open(task: PullTask): Boolean = task.state == Waiting || task.state == Overdue

  /** The newest request of each unit: the one that says where the unit stands. */
  def latest(tasks: Seq[PullTask]): List[PullTask] =
    tasks.groupBy(t => (t.recallNumber, t.unitId)).values.map(_.maxBy(_.taskId)).toList.sortBy(_.taskId)

  def summary(tasks: Seq[PullTask]): PullSummary =
    val now = latest(tasks)
    PullSummary(
      now.count(_.state != Cancelled),
      now.count(_.state == Confirmed),
      now.count(open),
      now.count(_.state == Overdue),
      now.count(_.state == Cancelled),
      tasks.filter(_.state == Confirmed).flatMap(_.quantity).map(_.toLong).sum
    )

  /** A unit can be asked when it was never asked, its request was cancelled, or it confirmed before the case
    * was last closed, so that a reopened case can ask again.
    */
  def askable(last: Option[PullTask], lastClosedAt: Option[String]): Boolean =
    last.forall { t =>
      t.state == Cancelled ||
      t.state == Confirmed && lastClosedAt.exists(closed => t.doneAt.exists(_ <= closed))
    }

  /** Why units cannot be asked to pull on this case, if they cannot. */
  def askRefusal(history: Seq[CaseEvent]): Option[String] =
    if history.isEmpty then Some("assess the recall first, then ask units to pull")
    else if CaseRules.closed(history) then Some("the case is closed: assess it again first")
    else if CaseRules.assessment(history).contains(CaseRules.NotUs) then
      Some("the recall is assessed as 'Not us': assess it again first")
    else None

  private def when(at: Option[String]): String = at.fold("")(_.replace('T', ' ').take(16) + " UTC")

  private def cancelledBy(task: PullTask): String =
    s"cancelled by ${task.doneBy.getOrElse("?")} at ${when(task.doneAt)}: ${task.note.getOrElse("")}"

  def confirmRefusal(task: PullTask): Option[String] =
    task.state match
      case Confirmed =>
        Some(
          s"${task.unitName} already confirmed: ${task.doneBy.getOrElse("?")} recorded " +
            s"${task.quantity.getOrElse(0)} removed at ${when(task.doneAt)}"
        )
      case Cancelled => Some(s"this request was ${cancelledBy(task)}")
      case _         => None

  def cancelRefusal(task: PullTask): Option[String] =
    Option.when(task.state == Cancelled)(s"this request was already ${cancelledBy(task)}")
