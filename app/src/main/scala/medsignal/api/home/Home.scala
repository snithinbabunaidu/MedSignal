package medsignal.api.home

import java.time.{LocalDate, LocalDateTime}
import java.util.regex.Pattern

import io.circe.Codec
import medsignal.api.alerts.{Decisions, Fresh}
import medsignal.api.impact.Answer
import medsignal.api.purchases.{Concern, SiteRecall}
import medsignal.api.recall.{CaseEvent, CaseRules}

/** One recall that concerns the site and is not finished: what the home page asks the reader to act on. */
final case class UrgentRecall(
    recallNumber: String,
    classification: String,
    firm: Option[String],
    product: Option[String],
    why: String,
    hasCase: Boolean,
    answer: String,
    news: Option[String] // why a recall that was decided is open work again
) derives Codec.AsObject

/** The recalls of the site by answer and class. `affected` counts those with no closed case. `notBought`
  * counts the recalls that are on the formulary only, with no matching purchase: they are kept apart from
  * `cannotTell` and from `toCheck`, which counts the "cannot tell" recalls nobody has recorded a step on.
  */
final case class RecallFigures(
    affected: Int,
    cannotTell: Int,
    byClass: List[ClassFigures],
    urgent: List[UrgentRecall],
    urgentTotal: Int,
    toCheck: Int,
    toCheckClassOne: Int,
    notBought: Int
) derives Codec.AsObject

final case class ClassFigures(classification: String, affected: Int, cannotTell: Int) derives Codec.AsObject

final case class AlertFigures(open: Int, overdue: Int) derives Codec.AsObject

/** `waiting` counts pull tasks with no confirmation, `units` the units they were asked of. */
final case class PullFigures(waiting: Int, overdue: Int, units: Int) derives Codec.AsObject

final case class Freshness(
    newestReport: Option[LocalDate],
    lastFeedSuccess: Option[String],
    stale: Boolean,
    sourceQuiet: Boolean
) derives Codec.AsObject

final case class NoticeHead(title: String, company: Option[String], link: String, publishedAt: Option[String])
    derives Codec.AsObject

final case class NoticeFigures(count: Int, latest: List[NoticeHead]) derives Codec.AsObject

/** First-run steps. A missing value means that part of the app is not installed yet. */
final case class Setup(
    users: Option[Boolean],
    formulary: Option[Boolean],
    purchases: Option[Boolean],
    units: Option[Boolean],
    checked: Option[Boolean]
) derives Codec.AsObject

/** The whole home page. A missing section could not be read: its tables are absent or the query failed. */
final case class HomePage(
    asOf: String,
    recalls: Option[RecallFigures],
    alerts: Option[AlertFigures],
    pulls: Option[PullFigures],
    openCases: Option[Int],
    freshness: Freshness,
    earlyNotices: Option[NoticeFigures],
    shortages: Option[Int],
    signalsPublished: Boolean,
    setup: Setup
) derives Codec.AsObject

/** The rules of the home page. Pure. */
object HomeRules:

  /** How many recalls the page lists one by one. */
  val Shown = 5

  /** At most 140 characters, cut between words and marked as cut. */
  def shortened(text: String): String =
    val line = text.trim.replaceAll("\\s+", " ")
    if line.length <= 140 then line
    else line.take(140).replaceAll("[\\s,;]+\\S*$", "") + "…"

  /** How many drugs in shortage are on the formulary: by NDC product, else by name as a whole word. */
  def shortages(
      listed: List[(String, Option[String])],
      formulary: List[(Option[String], Option[String])]
  ): Int =
    val products = formulary.flatMap(_._2).filter(_.length >= 9).map(_.take(9)).toSet
    val names = formulary
      .flatMap(_._1)
      .map(_.trim)
      .filter(_.length >= 3)
      .distinct
      .map(n => Pattern.compile(s"(?i)(?<![A-Z])${Pattern.quote(n)}(?![A-Z])"))
    listed
      .filter((name, ndc9) => ndc9.exists(products) || names.exists(_.matcher(name).find()))
      .map(_._1.toLowerCase)
      .distinct
      .size

  def recalls(
      concerns: List[Concern],
      cases: Map[String, List[CaseEvent]],
      fresh: Map[String, Fresh] = Map.empty
  ): RecallFigures =
    // bought or not is only known once purchases are loaded; until then `notBought` is false for all
    val (elsewhere, ours) = concerns.partition(_.notBought)
    def events(r: SiteRecall) = cases.getOrElse(r.recallNumber, Nil)
    // open work again when something is newer than the decision
    def again(r: SiteRecall) = fresh.get(r.recallNumber)
    def finished(r: SiteRecall) = again(r).isEmpty && Decisions.judged(events(r))
    // Class I is the shortest name, so the most serious sorts first
    val concerning = ours.map(_.recall).filter(_.answer != Answer.NoMatch)
    val affected = concerning.filter(r => r.answer == Answer.Affected && !finished(r))
    val unassessed = concerning.filter(r => r.answer == Answer.CannotTell && events(r).isEmpty)
    val cannotTell = concerning.filter(r => r.answer == Answer.CannotTell && !finished(r))
    val urgent = (affected ++ cannotTell.filter(again(_).isDefined))
      .sortBy(r => (r.classification.length, -r.reportDate.toEpochDay, r.recallNumber))
    RecallFigures(
      affected.size,
      cannotTell.size,
      (affected ++ cannotTell)
        .map(_.classification)
        .distinct
        .sortBy(c => (c.length, c))
        .map(c =>
          ClassFigures(c, affected.count(_.classification == c), cannotTell.count(_.classification == c))
        ),
      urgent
        .take(Shown)
        .map(r =>
          UrgentRecall(
            r.recallNumber,
            r.classification,
            r.firm,
            r.productText.map(shortened),
            r.why,
            events(r).nonEmpty,
            r.answer.text,
            again(r).map(_.words.mkString(". "))
          )
        ),
      urgent.size,
      unassessed.size,
      unassessed.count(_.classification == "Class I"),
      elsewhere.size
    )
