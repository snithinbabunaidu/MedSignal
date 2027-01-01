package medsignal.api.reports

import java.time.{Duration, Instant, LocalDate, ZoneId}

import io.circe.Codec
import medsignal.api.purchases.{SiteItem, SiteRecall}

/** A recall as the FDA published it. */
final case class RecallInfo(
    recallNumber: String,
    classification: Option[String] = None,
    status: Option[String] = None,
    firm: Option[String] = None,
    reason: Option[String] = None,
    productText: Option[String] = None,
    codeText: Option[String] = None,
    reportDate: Option[LocalDate] = None,
    initiationDate: Option[LocalDate] = None,
    terminationDate: Option[LocalDate] = None,
    sourceUrl: Option[String] = None,
    allLots: Boolean = false,
    lotRange: Boolean = false,
    ndcs: List[String] = Nil,
    lots: List[String] = Nil
) derives Codec.AsObject

/** A headline fact of the record. No value means it was not recorded. */
final case class Milestone(label: String, value: Option[String], detail: Option[String])
    derives Codec.AsObject

final case class AssessmentLine(value: String, note: Option[String], user: String, at: String)
    derives Codec.AsObject

final case class UnitLine(
    unit: String,
    status: String,
    askedBy: String,
    askedAt: String,
    dueAt: Option[String],
    quantity: Option[Int],
    by: Option[String],
    at: Option[String],
    note: Option[String],
    flag: Option[String]
) derives Codec.AsObject

final case class StepLine(
    step: String,
    note: Option[String],
    user: String,
    at: String
) derives Codec.AsObject

final case class CheckLine(at: String, user: Option[String], what: Option[String], answer: Option[String])
    derives Codec.AsObject

final case class TimeLine(
    at: String,
    source: String,
    step: String,
    user: Option[String],
    unit: Option[String],
    quantity: Option[Int],
    note: Option[String]
) derives Codec.AsObject

/** Who made a document, when, for which site. */
final case class Stamp(siteName: String, timeZone: String, generatedAt: String, generatedBy: Option[String])
    derives Codec.AsObject

/** The record of one recall for a surveyor. */
final case class RecallRecord(
    stamp: Stamp,
    recall: RecallInfo,
    published: Boolean,
    milestones: List[Milestone],
    assessments: List[AssessmentLine],
    finding: Option[SiteRecall],
    purchases: List[SiteItem],
    purchasesNote: String,
    units: List[UnitLine],
    unitsNote: Option[String],
    quantityTotal: Option[Int],
    steps: List[StepLine],
    checks: List[CheckLine],
    checksNote: Option[String],
    timeline: List[TimeLine]
) derives Codec.AsObject

object Records:

  private def unitLine(u: UnitState, now: Instant, zone: ZoneId): UnitLine =
    val status =
      if u.confirmed.isDefined then "Confirmed"
      else if u.cancelled.isDefined then "Cancelled"
      else "Not confirmed"
    val flag =
      if u.overdueAt(now) then Some("Overdue") else if u.late then Some("Confirmed late") else None
    UnitLine(
      u.task.unit,
      status,
      u.task.askedBy,
      Words.time(u.task.askedAt, zone),
      u.task.dueAt.map(Words.time(_, zone)),
      u.confirmed.flatMap(_.quantity),
      u.latest.map(_.user),
      u.latest.map(s => Words.time(s.at, zone)),
      u.latest.flatMap(_.note),
      flag
    )

  /** A place in a grouped alert is not an alert of the recall, and a review of the group is not one of it. */
  private def groupDetail(group: Group, log: Log, zone: ZoneId): String =
    val reviewed = log.alertSteps
      .filter(s => s.alertId == group.alertId && s.step == "acknowledged")
      .minByOption(_.at)
    s"Grouped automatically with older recalls into one alert about ${group.recallNumbers.size}, " +
      "not raised on its own. " + reviewed.fold("Nobody has reviewed the group.")(s =>
        s"${s.user} acknowledged the group on ${Words.time(s.at, zone)}; that is not a review of this recall."
      )

  private def milestones(state: CaseState, zone: ZoneId): List[Milestone] =
    def at(t: Instant) = Words.time(t, zone)
    val group = state.log.groups.minByOption(_.raisedAt)
    val raised = Milestone(
      "First raised by MedSignal",
      state.alert.map(a => at(a.raisedAt)).orElse(group.map(g => at(g.raisedAt))),
      state.alert.flatMap(_.title).orElse(group.map(groupDetail(_, state.log, zone)))
    )
    val acknowledged = Milestone(
      "Acknowledged",
      state.acknowledged.map((s, _) => s"${s.user}, ${at(s.at)}"),
      state.acknowledged.map((_, after) => s"${Words.span(after)} after the alert")
    )
    val assessed = state.log.cases.filter(_.step == "assess").sortBy(_.at).lastOption
    val assessment = Milestone(
      "Assessment",
      assessed.flatMap(_.assessment).map(Timeline.assessmentWords),
      assessed.map(c => s"${c.user}, ${at(c.at)}")
    )
    val live = state.units.filter(_.cancelled.isEmpty)
    val done = live.count(_.confirmed.isDefined)
    val pulls = Milestone(
      "Unit pulls confirmed",
      Option.when(live.nonEmpty)(s"$done of ${live.size}"),
      live
        .flatMap(_.confirmed)
        .map(_.at)
        .maxOption
        .map(t => s"latest confirmation ${at(t)}")
    )
    val closed = Milestone(
      "Case closed",
      state.closing.map(c => s"${c.user}, ${at(c.at)}"),
      state.closing match
        case Some(c) => c.note
        case None    =>
          Some(
            if state.log.cases.exists(_.step == "close") then "Closed once, then reopened. It is open now."
            else "The case is open."
          )
    )
    val total = (state.alert, state.closing) match
      case (Some(a), Some(c)) =>
        Milestone("Time from alert to close", Some(Words.span(Duration.between(a.raisedAt, c.at))), None)
      case (None, Some(c)) =>
        Milestone(
          "Time from alert to close",
          None,
          state.firstSeen.map(t =>
            s"No alert is recorded. From the first recorded step: ${Words.span(Duration.between(t, c.at))}."
          )
        )
      case _ => Milestone("Time from alert to close", None, None)
    List(raised, acknowledged, assessment, pulls, closed, total)

  /** The steps of a complete record that are absent, for the CSV. */
  def missing(state: CaseState): List[String] =
    List(
      "Alert raised by MedSignal" -> (state.alert.isDefined || state.log.groups.nonEmpty),
      "Alert acknowledged" -> state.acknowledged.isDefined,
      "Assessed" -> state.assessment.isDefined,
      "Pull asked" -> state.units.nonEmpty,
      "Pull confirmed" -> state.units.exists(_.confirmed.isDefined),
      "Case closed" -> state.closing.isDefined
    ).collect { case (step, false) => step }

  /** `log` may hold other recalls; only this one's rows are used. */
  def build(
      stamp: Stamp,
      recall: RecallInfo,
      published: Boolean,
      log: Log,
      finding: Option[SiteRecall],
      checksKept: Boolean,
      now: Instant,
      zone: ZoneId
  ): RecallRecord =
    val own = log.of(recall.recallNumber).before(now.plusSeconds(1))
    val state = CaseState(own)
    val units = state.units.map(unitLine(_, now, zone))
    val purchases = finding.toList.flatMap(_.items).filter(_.source == "purchase")
    val purchasesNote =
      if purchases.nonEmpty then
        "Matched when this page was made, from the purchases loaded in MedSignal. The match is not stored with the case."
      else
        "Not recorded: MedSignal matches no purchase to this recall now. Only open recalls are matched, and only loaded purchases, so this does not show that none were bought."
    val confirmed = state.units.flatMap(_.confirmed).flatMap(_.quantity)
    RecallRecord(
      stamp,
      recall,
      published,
      milestones(state, zone),
      own.cases
        .filter(_.step == "assess")
        .sortBy(_.at)
        .map(c =>
          AssessmentLine(
            c.assessment.fold("Not recorded")(Timeline.assessmentWords),
            c.note,
            c.user,
            Words.time(c.at, zone)
          )
        ),
      finding,
      purchases,
      purchasesNote,
      units,
      Option.when(units.isEmpty)("Not recorded: no unit was asked to pull this recall in MedSignal."),
      Option.when(confirmed.nonEmpty)(confirmed.sum),
      own.cases
        .sortBy(_.at)
        .map(c => StepLine(Timeline.caseStep(c.step, c.assessment), c.note, c.user, Words.time(c.at, zone))),
      own.checks
        .sortBy(_.at)
        .map(c => CheckLine(Words.time(c.at, zone), c.user, c.what, c.answer.map(Timeline.answerWords))),
      if !checksKept then Some("Not recorded: package checks are not kept on this installation.")
      else Option.when(own.checks.isEmpty)("Not recorded: no package check hit this recall."),
      (Timeline.of(own) ++ own.groups.flatMap(Timeline.ofGroup(_, own.alertSteps, recall.recallNumber)))
        .sortBy(_.at)
        .map(e => TimeLine(Words.time(e.at, zone), e.source, e.step, e.who, e.unit, e.quantity, e.note))
    )
