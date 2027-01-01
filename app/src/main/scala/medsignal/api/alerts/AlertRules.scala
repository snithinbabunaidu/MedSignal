package medsignal.api.alerts

import java.time.{LocalDate, LocalDateTime}

import medsignal.api.impact.Answer
import medsignal.api.purchases.SiteRecall

/** What has already been alerted about one recall. */
final case class Known(rank: Int, affected: Boolean)

/** A recall that gets an alert of its own. `change` says why when it had one before. */
final case class NewAlert(recall: SiteRecall, key: String, change: Option[String])

/** What one run raises: an alert for each of `single`, and one for all of `backlog` together. */
final case class Plan(single: List[NewAlert], backlog: List[SiteRecall])

/** Hours to acknowledge, by class. Class III and not yet classified share one. */
final case class DueHours(classI: Int, classII: Int, classIII: Int):
  def of(classification: String): Int = AlertRules.rank(classification) match
    case 1 => classI
    case 2 => classII
    case _ => classIII

/** When an alert is raised, due, overdue or sent again. Pure. */
object AlertRules:

  /** Recalls reported longer ago than this do not get an alert of their own. */
  val BacklogDays: Int = 30

  /** A message is tried this many times; the waits between double from five minutes. */
  val MaxAttempts: Int = 6

  val DefaultDue: DueHours = DueHours(4, 24, 72)

  /** 1 is the most serious. Class III and not yet classified are the same. */
  def rank(classification: String): Int = classification.trim match
    case "Class I"  => 1
    case "Class II" => 2
    case _          => 3

  /** FDA's words for a recall that is over. */
  def recallClosed(status: String): Boolean =
    Set("terminated", "completed").contains(status.trim.toLowerCase)

  /** Why a recall that was alerted before needs a new alert, if it does. */
  def change(known: Seq[Known], recall: SiteRecall): Option[String] =
    if known.isEmpty then None
    else if rank(recall.classification) < known.map(_.rank).min then
      Some(s"Now ${recall.classification}, higher than before.")
    else if recall.answer == Answer.Affected && !known.exists(_.affected) then
      Some("The answer is now affected.")
    else None

  /** An affected recall gets its own alert. A `no_match` recall gets none. Only an old recall that cannot be
    * told about joins the backlog. A recall that a person has judged (`judged`) gets none here: only what is
    * newer than the decision raises one, and `Decisions` says what that is.
    *
    * @param cleared
    *   how often each recall turned to `no_match` after it was alerted; it makes the next key a new one
    */
  def plan(
      recalls: List[SiteRecall],
      known: Map[String, List[Known]],
      judged: Set[String],
      today: LocalDate,
      cleared: Map[String, Int] = Map.empty
  ): Plan =
    val from = today.minusDays(BacklogDays)
    def again(number: String) = cleared.get(number).fold("")(n => s":again$n")
    val (unseen, seen) = recalls
      .distinctBy(_.recallNumber)
      .filter(r => r.answer != Answer.NoMatch && !judged.contains(r.recallNumber))
      .partition(r => !known.contains(r.recallNumber))
    val (affected, unsure) = unseen.partition(_.answer == Answer.Affected)
    val (recent, older) = unsure.partition(!_.reportDate.isBefore(from))
    val first = (affected ++ recent).map(r => NewAlert(r, r.recallNumber + again(r.recallNumber), None))
    val changed = seen.flatMap { r =>
      change(known(r.recallNumber), r).map { why =>
        val answer = if r.answer == Answer.Affected then "affected" else "open"
        val key = s"${r.recallNumber}:class${rank(r.classification)}:$answer${again(r.recallNumber)}"
        NewAlert(r, key, Some(why))
      }
    }
    Plan(first ++ changed, older)

  /** The words of the one alert for the older recalls. */
  def backlogDetail(recalls: List[SiteRecall]): String =
    def classes(r: Int) = recalls.count(x => rank(x.classification) == r)
    val what = if recalls.size == 1 then "open recall" else "open recalls"
    s"${recalls.size} $what reported more than $BacklogDays days ago that we cannot tell about: " +
      s"${classes(1)} Class I, ${classes(2)} Class II, ${classes(3)} Class III or not yet classified."

  val Open = "open"
  val Acknowledged = "acknowledged"
  val Overdue = "overdue"
  val Resolved = "resolved"

  /** The state, from the steps recorded and the due time. It is never stored. */
  def state(steps: Seq[String], dueAt: LocalDateTime, now: LocalDateTime): String =
    if steps.contains("resolved") then Resolved
    else if steps.contains("acknowledged") then Acknowledged
    else if !now.isBefore(dueAt) then Overdue
    else Open

  /** When a message that failed `failures` times may be tried again; never after the last attempt. */
  def nextAttempt(failures: Int, lastFailure: LocalDateTime): Option[LocalDateTime] =
    Option.when(failures < MaxAttempts)(lastFailure.plusMinutes(5L << (math.max(failures, 1) - 1)))
