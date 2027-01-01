package medsignal.api.reports

import java.time.{Duration, Instant, YearMonth, ZoneId}
import java.time.format.DateTimeFormatter
import java.util.Locale

import io.circe.Codec
import medsignal.api.impact.Answer
import medsignal.api.purchases.SiteRecall

/** A number of the packet with the words that say what it counts. */
final case class Figure(label: String, value: String, definition: String) derives Codec.AsObject

final case class PacketRecall(
    recallNumber: String,
    classification: Option[String],
    firm: Option[String],
    product: Option[String],
    firstSeen: String,
    isNew: Boolean,
    assessment: Option[String],
    acknowledgedAfter: Option[String],
    closedAt: Option[String],
    open: Boolean
) derives Codec.AsObject

final case class Overdue(
    recallNumber: String,
    classification: Option[String],
    firm: Option[String],
    what: String,
    due: String
) derives Codec.AsObject

/** A recall that matches a purchase and that no person has assessed. */
final case class Unassessed(
    recallNumber: String,
    classification: String,
    firm: Option[String],
    product: Option[String]
) derives Codec.AsObject

/** The recalls part of the packet. `gap` comes first on the page; `grouped` says what stands in grouped
  * alerts, one line each.
  */
final case class Handling(
    summary: String,
    figures: List[Figure],
    recalls: List[PacketRecall],
    overdue: List[Overdue],
    gap: List[Unassessed],
    grouped: List[String]
)

/** A line of the shortage table, as far as its columns could be read. */
final case class ShortageRow(
    name: Option[String],
    ndc: Option[String] = None,
    rxcui: Option[String] = None,
    status: Option[String] = None,
    company: Option[String] = None,
    availability: Option[String] = None,
    updated: Option[String] = None
)

final case class Shortage(
    name: String,
    status: Option[String],
    availability: Option[String],
    packages: Int,
    formulary: List[String],
    updated: Option[String]
) derives Codec.AsObject

final case class ShortageSection(items: List[Shortage], note: String) derives Codec.AsObject

final case class LabelChange(date: String, drug: Option[String], from: Option[String], to: Option[String])
    derives Codec.AsObject

final case class NewSignal(date: String, drug: String, reaction: String, reports: Option[Long])
    derives Codec.AsObject

/** `total` counts all of the month's rows; `items` holds the first of them. */
final case class LabelSection(total: Int, items: List[LabelChange]) derives Codec.AsObject

final case class SignalSection(total: Int, items: List[NewSignal], note: String) derives Codec.AsObject

final case class Packet(
    stamp: Stamp,
    month: String,
    monthName: String,
    period: String,
    partial: Boolean,
    summary: String,
    figures: List[Figure],
    recalls: List[PacketRecall],
    overdue: List[Overdue],
    gap: List[Unassessed],
    grouped: List[String],
    shortages: ShortageSection,
    labels: Option[LabelSection],
    signals: Option[SignalSection]
) derives Codec.AsObject

/** The span of one month in the site's time zone, cut at `now` while the month runs. */
final case class Period(month: YearMonth, start: Instant, cutoff: Instant, partial: Boolean):
  def holds(t: Instant): Boolean = !t.isBefore(start) && t.isBefore(cutoff)

object Period:

  /** None for a month that has not started. */
  def of(month: YearMonth, zone: ZoneId, now: Instant): Option[Period] =
    val start = month.atDay(1).atStartOfDay(zone).toInstant
    val end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant
    Option.when(!start.isAfter(now))(
      Period(month, start, if now.isBefore(end) then now else end, now.isBefore(end))
    )

object Packets:

  private val MonthName = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)

  /** The middle value; the mean of the two middle ones for an even number. */
  def median(values: List[Double]): Option[Double] =
    val s = values.sorted
    Option.when(s.nonEmpty)((s((s.size - 1) / 2) + s(s.size / 2)) / 2)

  private def hours(d: Duration): Double = d.toMinutes / 60.0

  private def recallsWord(n: Int): String = Words.count(n, "recall", "recalls")

  private def short(text: String): String = if text.length > 140 then text.take(139) + "…" else text

  /** One line for each grouped alert that stood in the month: how many recalls, and whether it was reviewed.
    */
  private def groupedLines(log: Log, period: Period, zone: ZoneId): List[String] =
    val until = log.before(period.cutoff)
    until.groups.sortBy(_.raisedAt).flatMap { g =>
      val review = until.alertSteps
        .filter(s => s.alertId == g.alertId && s.step == "acknowledged")
        .minByOption(_.at)
      val n = g.recallNumbers.size
      val words =
        s"One alert groups $n older ${
            if n == 1 then "recall" else "recalls"
          } that could not be told from your records: "
      // a group reviewed before the month began is no longer news
      Option.unless(review.exists(_.at.isBefore(period.start)))(
        words + review.fold("not reviewed.")(s => s"reviewed by ${s.user} on ${Words.time(s.at, zone)}.")
      )
    }

  /** Open recalls that match a purchase (`Impact` says affected) and that no person has assessed. */
  private def matchingPurchases(matched: List[SiteRecall]): List[SiteRecall] =
    matched.filter(_.items.exists(i => i.source == "purchase" && i.answer == Answer.Affected))

  private def overdue(
      all: List[(String, CaseState)],
      info: Map[String, RecallInfo],
      cutoff: Instant,
      zone: ZoneId
  ): List[Overdue] =
    def line(number: String, what: String, due: Instant) =
      Overdue(
        number,
        info.get(number).flatMap(_.classification),
        info.get(number).flatMap(_.firm),
        what,
        Words.time(due, zone)
      )
    val alerts = all.flatMap((number, state) =>
      state.log.alerts
        .filterNot(a =>
          state.log.alertSteps
            .exists(s => s.alertId == a.alertId && (s.step == "acknowledged" || s.step == "resolved"))
        )
        .flatMap(a => a.dueAt.filter(_.isBefore(cutoff)).map(line(number, "Alert not acknowledged", _)))
    )
    val pulls = all.flatMap((number, state) =>
      state.units
        .filter(_.overdueAt(cutoff))
        .flatMap(u => u.task.dueAt.map(line(number, s"Pull not confirmed: ${u.task.unit}", _)))
    )
    alerts ++ pulls

  /** Every figure of the recalls part. Pure: the same records and the same moment give the same answer.
    *
    * @param matched
    *   the open recalls that concern the site now; None when they could not be matched
    */
  def recalls(
      log: Log,
      info: Map[String, RecallInfo],
      period: Period,
      zone: ZoneId,
      matched: Option[List[SiteRecall]] = Some(Nil),
      purchasesLoaded: Boolean = true
  ): Handling =
    val name = MonthName.format(period.month)
    val end = if period.partial then "the time this page was made" else "the end of the month"
    val until = log.before(period.cutoff)
    val tracked = until.recallNumbers.map(n => n -> CaseState(until.of(n)))
    val acted = Timeline
      .of(until)
      .filter(e => Timeline.byPerson(e) && period.holds(e.at))
      .map(_.recallNumber)
      .toSet
    val handled = tracked.filter((n, _) => acted(n))
    val isNew = tracked.filter((_, s) => s.alert.exists(a => period.holds(a.raisedAt))).map(_._1).toSet
    val open = tracked.filterNot((_, s) => s.closed)
    val closed = handled.filter((_, s) => s.closing.exists(c => period.holds(c.at)))
    val live = tracked.filter((n, s) => acted(n) || !s.closed)
    val affected = live.count((_, s) => s.assessment.contains("affects_us"))
    val cannotTell = live.count((_, s) => s.assessment.contains("cannot_tell"))
    val ackHours = handled.flatMap((_, s) =>
      s.acknowledged.filter((step, _) => period.holds(step.at)).map((_, d) => hours(d))
    )
    val closeHours = closed.flatMap((_, s) =>
      for
        from <- s.firstSeen
        close <- s.closing
      yield hours(Duration.between(from, close.at))
    )
    val late = overdue(tracked, info, period.cutoff, zone)
    val lateRecalls = late.map(_.recallNumber).distinct.size

    // what matches and what was assessed are both as of now, whatever the month
    val matching = matched.map(matchingPurchases).filter(m => m.nonEmpty || purchasesLoaded)
    val gap = matching.toList.flatten
      .filter(r => CaseState(log.of(r.recallNumber)).assessment.isEmpty)
      .sortBy(r => (r.classification.length, r.recallNumber))
      .map(r => Unassessed(r.recallNumber, r.classification, r.firm, r.productText.map(short)))
    val unknown =
      if matched.isEmpty then "The purchases could not be matched when this page was made."
      else "No purchases are loaded, so none can be matched."

    def medianFigure(label: String, values: List[Double], definition: String, none: String) =
      Figure(
        label,
        median(values).fold("Not recorded")(Words.hours),
        if values.isEmpty then none else s"$definition Median of ${recallsWord(values.size)}."
      )

    val gapFigure = Option.when(gap.nonEmpty)(
      Figure(
        "Match purchases, not assessed",
        gap.size.toString,
        "Open recalls that match a loaded purchase and have no assessment by a person, as of when this page was made."
      )
    )
    val figures = gapFigure.toList ++ List(
      Figure(
        "Match purchases now",
        matching.fold("Not recorded")(_.size.toString),
        if matching.isEmpty then unknown
        else
          "Open recalls MedSignal finds affected in a loaded purchase, as of when this page was made. Matched by software, not assessed."
      ),
      Figure(
        "Assessed as affecting us",
        affected.toString,
        s"Recalls whose latest assessment by a person at $end is \"affects us\", open or acted on in $name. Assessed as cannot tell: $cannotTell."
      ),
      Figure(
        "Handled",
        handled.size.toString,
        s"Recalls a person acted on in $name: acknowledged or assigned the alert, assessed, noted, asked or confirmed a pull, notified, returned, replaced or closed."
      ),
      Figure(
        "New",
        isNew.size.toString,
        s"Recalls whose own alert was raised in $name. Grouped older recalls are not counted."
      ),
      Figure("Closed", closed.size.toString, s"Recalls closed in $name and still closed at $end."),
      Figure(
        "Still open",
        open.size.toString,
        s"Recalls with their own alert, a case or a pull, not closed at $end, whether or not anyone has acted."
      ),
      medianFigure(
        "Median time to acknowledge",
        ackHours,
        s"From the alert to its first acknowledgment, for acknowledgments recorded in $name.",
        s"No recall's alert was acknowledged in $name, as far as MedSignal records."
      ),
      medianFigure(
        "Median time to close",
        closeHours,
        s"From the first raising to the close, for recalls closed in $name.",
        s"No recall was closed in $name, as far as MedSignal records."
      ),
      Figure(
        "Overdue",
        lateRecalls.toString,
        s"Recalls with their own alert not acknowledged, or a unit pull not confirmed, past its due time at $end. Listed by name below."
      )
    )
    val grouped = groupedLines(log, period, zone)
    val first =
      if gap.isEmpty then ""
      else if gap.size == 1 then "1 recall matches your purchases and has not been assessed. "
      else s"${gap.size} recalls match your purchases and have not been assessed. "
    val counts =
      if tracked.isEmpty then
        s"$name: MedSignal records no recall activity. This does not show that no recall applied."
      else
        s"$name: ${recallsWord(handled.size)} handled by a person, ${isNew.size} new, " +
          s"${closed.size} closed, ${open.size} still open, $lateRecalls overdue."
    val lines = handled.map { (number, s) =>
      val own = info.get(number)
      PacketRecall(
        number,
        own.flatMap(_.classification),
        own.flatMap(_.firm),
        own.flatMap(_.productText).map(short),
        s.firstSeen.fold("Not recorded")(Words.time(_, zone)),
        isNew(number),
        s.assessment.map(Timeline.assessmentWords),
        s.acknowledged.map((_, d) => Words.span(d)),
        s.closing.map(c => Words.time(c.at, zone)),
        !s.closed
      )
    }
    Handling(
      first + counts,
      figures,
      lines.sortBy(r => (r.classification.fold(9)(_.length), r.recallNumber)),
      late,
      gap,
      grouped
    )

  private def digits(s: String): String = s.filter(_.isDigit)

  /** The first nine digits of an NDC written with dashes, as eleven digits or as a product code. */
  def productKey(ndc: String): Option[String] =
    ndc.trim.split("-").toList match
      case labeler :: product :: rest
          if rest.size <= 1 && labeler.length <= 5 && product.length <= 4 &&
            digits(labeler) == labeler && digits(product) == product =>
        Some(("00000" + labeler).takeRight(5) + ("0000" + product).takeRight(4))
      case one :: Nil if digits(one) == one && (one.length == 11 || one.length == 9) => Some(one.take(9))
      case _                                                                         => None

  private def named(name: String, inText: String): Boolean =
    val n = name.trim.toLowerCase(Locale.ROOT)
    n.length >= 4 && s"(?<![a-z])${java.util.regex.Pattern.quote(n)}(?![a-z])".r
      .findFirstIn(inText.toLowerCase(Locale.ROOT))
      .isDefined

  private def current(status: Option[String]): Boolean =
    status.forall { s =>
      val low = s.toLowerCase(Locale.ROOT)
      !low.contains("resolved") && !low.contains("discontinu")
    }

  /** Current shortages of drugs on the formulary. `rows` is None when there is no shortage table. */
  def shortages(
      rows: Option[List[ShortageRow]],
      formulary: List[(Option[String], Option[String], Option[String])]
  ): ShortageSection =
    rows match
      case None      => ShortageSection(Nil, "Not available: this installation holds no shortage data.")
      case Some(Nil) => ShortageSection(Nil, "Not available: no shortage data is loaded.")
      case Some(_) if formulary.isEmpty =>
        ShortageSection(Nil, "No formulary is loaded, so shortages cannot be matched to it.")
      case Some(all) =>
        val matched = all.filter(r => current(r.status)).flatMap { r =>
          val own = formulary.collect {
            case (name, ndc, rxcui)
                if ndc.flatMap(productKey).exists(k => r.ndc.flatMap(productKey).contains(k)) ||
                  rxcui.exists(r.rxcui.contains) ||
                  name.exists(n => r.name.exists(named(n, _))) =>
              name.orElse(ndc).getOrElse("")
          }
          Option.when(own.nonEmpty)((r, own))
        }
        val items = matched
          .groupBy((r, _) => (r.name.getOrElse(r.ndc.getOrElse("Name not given")), r.status))
          .toList
          .map { case ((name, status), group) =>
            Shortage(
              name,
              status,
              group.flatMap(_._1.availability).distinct.sorted.headOption,
              group.size,
              group.flatMap(_._2).distinct.sorted,
              group.flatMap(_._1.updated).maxOption
            )
          }
          .sortBy(s => (s.name.toLowerCase(Locale.ROOT), s.status))
        val how =
          "Shortages as loaded when this page was made, not as they stood in the month. Matched to the formulary by NDC, drug code or name; a match by name can be wrong, and a drug written another way can be missed."
        ShortageSection(
          items,
          if items.isEmpty then s"No current shortage was matched to the formulary. $how" else how
        )
