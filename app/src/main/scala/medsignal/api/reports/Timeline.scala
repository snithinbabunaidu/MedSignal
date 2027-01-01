package medsignal.api.reports

import java.time.{Duration, Instant, ZoneId, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.Locale

import medsignal.api.alerts.AlertStore
import medsignal.api.recall.{CaseEvent, CaseRules}

/** What was recorded about recalls, as read from the tables of the app. Times are instants; the tables hold
  * them in UTC. A list is empty when its table is missing, and empty is never read as "nothing happened".
  */
final case class AlertRow(
    alertId: String,
    recallNumber: String,
    title: Option[String],
    raisedAt: Instant,
    dueAt: Option[Instant]
)

/** One alert about many older recalls. It is not an alert of any of them: what a person does with it is done
  * to the group, and never counts as work on one of its recalls.
  */
final case class Group(
    alertId: String,
    recallNumbers: List[String],
    raisedAt: Instant,
    dueAt: Option[Instant]
)

final case class AlertStep(alertId: String, step: String, user: String, note: Option[String], at: Instant)

final case class CaseRow(
    recallNumber: String,
    step: String,
    assessment: Option[String],
    note: Option[String],
    user: String,
    at: Instant
)

final case class PullRow(
    taskId: String,
    recallNumber: String,
    unit: String,
    askedBy: String,
    askedAt: Instant,
    dueAt: Option[Instant]
)

final case class PullStep(
    taskId: String,
    step: String,
    quantity: Option[Int],
    note: Option[String],
    user: String,
    at: Instant
)

/** A package check that hit one recall. */
final case class CheckRow(
    recallNumber: String,
    what: Option[String],
    answer: Option[String],
    user: Option[String],
    at: Instant
)

final case class Log(
    alerts: List[AlertRow] = Nil,
    alertSteps: List[AlertStep] = Nil,
    cases: List[CaseRow] = Nil,
    pulls: List[PullRow] = Nil,
    pullSteps: List[PullStep] = Nil,
    checks: List[CheckRow] = Nil,
    groups: List[Group] = Nil
):

  /** What was recorded before `end`: the state of things at that moment. */
  def before(end: Instant): Log =
    Log(
      alerts.filter(_.raisedAt.isBefore(end)),
      alertSteps.filter(_.at.isBefore(end)),
      cases.filter(_.at.isBefore(end)),
      pulls.filter(_.askedAt.isBefore(end)),
      pullSteps.filter(_.at.isBefore(end)),
      checks.filter(_.at.isBefore(end)),
      groups.filter(_.raisedAt.isBefore(end))
    )

  def of(recallNumber: String): Log =
    val own = alerts.filter(_.recallNumber == recallNumber)
    val grouped = groups.filter(_.recallNumbers.contains(recallNumber))
    val ids = (own.map(_.alertId) ++ grouped.map(_.alertId)).toSet
    val tasks = pulls.filter(_.recallNumber == recallNumber)
    val taskIds = tasks.map(_.taskId).toSet
    Log(
      own,
      alertSteps.filter(s => ids(s.alertId)),
      cases.filter(_.recallNumber == recallNumber),
      tasks,
      pullSteps.filter(s => taskIds(s.taskId)),
      checks.filter(_.recallNumber == recallNumber),
      grouped
    )

  /** The recalls the site has to answer for: an alert of their own, a case or a pull. Neither a package check
    * nor a place in a grouped alert makes one.
    */
  def recallNumbers: List[String] =
    (alerts.map(_.recallNumber) ++ cases.map(_.recallNumber) ++ pulls.map(_.recallNumber)).distinct.sorted

/** One thing that happened. `who` is empty when the system did it. */
final case class Entry(
    at: Instant,
    recallNumber: String,
    source: String,
    step: String,
    who: Option[String],
    unit: Option[String],
    quantity: Option[Int],
    note: Option[String]
)

/** Where one unit's pull stands: the latest confirmation or cancellation counts, earlier ones stay listed. */
final case class UnitState(task: PullRow, latest: Option[PullStep]):
  def confirmed: Option[PullStep] = latest.filter(_.step == "confirmed")
  def cancelled: Option[PullStep] = latest.filter(_.step == "cancelled")
  def overdueAt(cutoff: Instant): Boolean = latest.isEmpty && task.dueAt.exists(_.isBefore(cutoff))
  def late: Boolean = confirmed.exists(c => task.dueAt.exists(c.at.isAfter))

/** What one recall's records say. Pure. */
final case class CaseState(log: Log):

  private val events: List[CaseEvent] =
    log.cases.sortBy(_.at).map(c => CaseEvent(c.step, c.assessment, c.note, c.user, c.at.toString))

  val alert: Option[AlertRow] = log.alerts.minByOption(_.raisedAt)

  /** When the site first had to do with the recall: the alert, else the first step or pull recorded. */
  val firstSeen: Option[Instant] =
    alert.map(_.raisedAt).orElse((log.cases.map(_.at) ++ log.pulls.map(_.askedAt)).minOption)

  /** The first acknowledgment and how long after its own alert it came. */
  val acknowledged: Option[(AlertStep, Duration)] =
    log.alertSteps
      .filter(_.step == "acknowledged")
      .sortBy(_.at)
      .headOption
      .flatMap(s => log.alerts.find(_.alertId == s.alertId).map(a => s -> Duration.between(a.raisedAt, s.at)))

  val assessment: Option[String] = CaseRules.assessment(events)

  val closed: Boolean = CaseRules.closed(events)

  /** The close that stands; none while the case is open, also when it was closed and then reopened. */
  val closing: Option[CaseRow] =
    if closed then log.cases.sortBy(_.at).reverse.find(_.step == CaseRules.Close) else None

  val units: List[UnitState] =
    log.pulls
      .sortBy(p => (p.unit, p.askedAt))
      .map(p =>
        UnitState(
          p,
          log.pullSteps
            .filter(s => s.taskId == p.taskId && (s.step == "confirmed" || s.step == "cancelled"))
            .sortBy(_.at)
            .lastOption
        )
      )

object Timeline:

  private val AlertWords = Map(
    "acknowledged" -> "Alert acknowledged",
    "assigned" -> "Alert assigned",
    "escalated" -> "Alert escalated",
    "note" -> "Alert note",
    "sent" -> "Alert message sent",
    "send_failed" -> "Alert message failed to send",
    "resolved" -> "Alert resolved"
  )

  private val CaseWords = Map(
    "pull" -> "Pulled from shelves",
    "notify" -> "Staff notified",
    "return" -> "Returned to supplier",
    "replace" -> "Replaced",
    "close" -> "Case closed",
    "ask" -> "Units asked to pull",
    "note" -> "Case note"
  )

  /** How the app's own note ends on the `pull` step it adds to a case when a unit confirms. */
  private val AddedPull = "the first unit to confirm stock removed."

  /** True for what a person did. What MedSignal does by itself has no name on it here. */
  def byPerson(e: Entry): Boolean = e.who.isDefined && e.source != "check"

  /** A step of an alert. One that MedSignal recorded by itself says so and carries no name. */
  private def alertEntry(s: AlertStep, recallNumber: String, grouped: Boolean): Entry =
    val words = AlertWords.getOrElse(s.step, s.step)
    val (what, note) =
      if s.step == "assigned" then
        val lines = s.note.getOrElse("").split("\n", 2)
        (s"Alert assigned to ${lines.head}", lines.lift(1))
      else (words, s.note)
    val who = Option.when(s.user != AlertStore.System)(s.user)
    val step = (if grouped then s"Grouped alert: $what" else what) +
      (if who.isEmpty then " (automatic)" else "")
    Entry(s.at, recallNumber, "alert", step, who, None, None, note)

  /** What happened to a grouped alert, written under `label`: a recall number, or the group itself. */
  def ofGroup(group: Group, steps: List[AlertStep], label: String): List[Entry] =
    val raised = Entry(
      group.raisedAt,
      label,
      "alert",
      s"Grouped by MedSignal into one alert about ${group.recallNumbers.size} older recalls (automatic)",
      None,
      None,
      None,
      None
    )
    raised :: steps.filter(_.alertId == group.alertId).map(alertEntry(_, label, grouped = true))

  def assessmentWords(value: String): String = value match
    case "affects_us"  => "Affects us"
    case "not_us"      => "Not us"
    case "cannot_tell" => "Cannot tell"
    case other         => other

  def caseStep(step: String, assessment: Option[String]): String =
    if step == CaseRules.Assess then s"Assessed: ${assessment.fold("Not recorded")(assessmentWords)}"
    else CaseWords.getOrElse(step, step)

  def answerWords(answer: String): String = answer match
    case "affected"    => "Affected"
    case "cannot_tell" => "Cannot tell"
    case "no_match"    => "No match found"
    case other         => other

  /** Everything recorded, oldest first. */
  def of(log: Log): List[Entry] =
    val alertRecalls = log.alerts.groupMap(_.alertId)(_.recallNumber)
    val tasks = log.pulls.map(p => p.taskId -> p).toMap
    val raised = log.alerts.map(a =>
      Entry(a.raisedAt, a.recallNumber, "alert", "Alert raised by MedSignal", None, None, None, a.title)
    )
    val alertSteps = log.alertSteps.flatMap(s =>
      alertRecalls.getOrElse(s.alertId, Nil).map(alertEntry(s, _, grouped = false))
    )
    val cases = log.cases.map(c =>
      Entry(
        c.at,
        c.recallNumber,
        "case",
        if c.step == CaseRules.Pull && c.note.exists(_.endsWith(AddedPull)) then
          "Pulled from shelves (added automatically from a unit's confirmation)"
        else caseStep(c.step, c.assessment),
        Some(c.user),
        None,
        None,
        c.note
      )
    )
    val asked = log.pulls.map(p =>
      Entry(p.askedAt, p.recallNumber, "pull", "Pull asked", Some(p.askedBy), Some(p.unit), None, None)
    )
    val answered = log.pullSteps.flatMap(s =>
      tasks
        .get(s.taskId)
        .map { p =>
          val words = s.step match
            case "confirmed" => "Pull confirmed"
            case "cancelled" => "Pull cancelled"
            case other       => other
          Entry(s.at, p.recallNumber, "pull", words, Some(s.user), Some(p.unit), s.quantity, s.note)
        }
    )
    val checks = log.checks.map { c =>
      val words = c.answer.fold("Package checked")(a => s"Package checked: ${answerWords(a)}")
      Entry(c.at, c.recallNumber, "check", words, c.user, None, None, c.what)
    }
    (raised ++ alertSteps ++ cases ++ asked ++ answered ++ checks).sortBy(e => (e.at, e.recallNumber))

/** How times and spans are written in documents: one time zone for the whole page. */
object Words:

  private val Minute = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

  def time(at: Instant, zone: ZoneId): String = Minute.format(at.atZone(zone))

  def utc(at: Instant): String = Minute.format(at.atZone(ZoneOffset.UTC))

  def span(d: Duration): String =
    val minutes = math.max(0L, d.toMinutes)
    if minutes < 60 then s"$minutes min"
    else if minutes < 48 * 60 then s"${minutes / 60} h ${minutes % 60} min"
    else s"${minutes / (24 * 60)} d ${(minutes / 60) % 24} h"

  def hours(value: Double): String = String.format(Locale.ROOT, "%.1f h", Double.box(value))

  def count(n: Int, one: String, many: String): String = s"$n ${if n == 1 then one else many}"

/** Comma-separated text that a spreadsheet can open without running any cell of it. */
object CsvOut:

  private val Starters = Set('=', '+', '-', '@', '\t', '\r', '\n', '＝', '＋', '－', '＠')

  /** A cell that a spreadsheet would read as a formula gets a leading apostrophe. */
  def safe(value: String): String =
    if value.headOption.exists(Starters) || value.stripLeading.headOption.exists(Starters) then s"'$value"
    else value

  def cell(value: String): String = "\"" + safe(value).replace("\"", "\"\"") + "\""

  def write(header: List[String], rows: List[List[String]]): String =
    (header :: rows).map(_.map(cell).mkString(",")).mkString("\uFEFF", "\r\n", "\r\n")

  def timeline(entries: List[Entry], zone: ZoneId, missing: List[(String, String)] = Nil): String =
    val header = List(
      "recall_number",
      "time_utc",
      s"time_local (${zone.getId})",
      "source",
      "step",
      "by",
      "unit",
      "quantity",
      "note"
    )
    val recorded = entries.map(e =>
      List(
        e.recallNumber,
        Words.utc(e.at),
        Words.time(e.at, zone),
        e.source,
        e.step,
        e.who.getOrElse(if e.source == "alert" then "MedSignal" else ""),
        e.unit.getOrElse(""),
        e.quantity.fold("")(_.toString),
        e.note.getOrElse("")
      )
    )
    val absent = missing.map((number, step) => List(number, "", "", "", step, "", "", "", "Not recorded"))
    write(header, recorded ++ absent)
