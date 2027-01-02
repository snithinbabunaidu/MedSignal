package medsignal.api.home

import java.time.{LocalDate, LocalDateTime}
import java.util.regex.Pattern

import io.circe.Codec
import medsignal.api.ChangeEvent
import medsignal.api.alerts.{Decisions, Fresh}
import medsignal.api.impact.Answer
import medsignal.api.purchases.{Concern, SiteRecall}
import medsignal.api.recall.{CaseEvent, CaseRules}
import medsignal.api.signalfile.LastLoad
import medsignal.api.signals.OurDrugs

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

/** One signal of the review queue whose reaction is not on the label. `tier` says why it ranks. */
final case class SignalHead(
    rxcui: String,
    drug: String,
    term: String,
    reaction: String, // the term in normal case
    reports: Long,
    serious: Option[Long],
    tier: Option[Int],
    why: Option[String],
    status: String,
    ai: Option[String] = None, // where the AI and the rules differ: `waiting`, `confirm` or `reject`
    closeOnLabel: List[String] = Nil // close reactions the label does state
) derives Codec.AsObject

/** What the AI reading says about the reactions the answer counts. `unchecked` of them it found on the label
  * and nobody has checked. `read` is false when the reading is published but could not be read.
  */
final case class AiDoubts(read: Boolean, unchecked: Long, line: String) derives Codec.AsObject

/** What of the site's drug list the signals cover: `covered` drugs, and up to `HomeRules.MissingShown` names
  * of the `missing` ones. `ndcOnly` lines give no name to match by.
  */
final case class ListFigures(covered: Int, missing: Int, missingNames: List[String], ndcOnly: Int)
    derives Codec.AsObject

/** The review queue, limited to reactions that the rules did not find on the label. `published` is false
  * until the signals are loaded; `compared` is false when no signal was compared with a label, so that no
  * count means anything. `ai` is absent while no AI reading is published. `newestQuarter` is the newest
  * quarter of FDA reports in the signals, and `outdated` says that FDA should have published a newer one.
  * `list` is there when the site has uploaded its drugs: only those are counted then.
  */
final case class SignalFigures(
    published: Boolean,
    count: Long,
    top: List[SignalHead],
    compared: Boolean,
    drugsWithoutLabel: Int,
    dataDate: Option[String],
    ai: Option[AiDoubts] = None,
    newestQuarter: Option[String] = None,
    outdated: Boolean = false,
    list: Option[ListFigures] = None
) derives Codec.AsObject

final case class KindCount(kind: String, count: Int) derives Codec.AsObject

final case class ChangeLine(
    kind: String,
    key: String,
    rxcui: Option[String],
    drug: Option[String],
    reaction: Option[String],
    before: Option[String],
    after: Option[String]
) derives Codec.AsObject

/** What the newest data update found. `checked` is its day and `since` the day it is compared with.
  * `published` is false where no change record is published.
  */
final case class DataChanges(
    published: Boolean,
    checked: Option[String],
    since: Option[String],
    counts: List[KindCount],
    items: List[ChangeLine],
    line: String
) derives Codec.AsObject

/** A recall alert raised in the last 24 hours: a recall first seen, one that changed, or news that reopened a
  * decided one.
  */
final case class RecallChange(
    recallNumber: String,
    classification: String,
    title: String,
    answer: Option[String],
    what: String
) derives Codec.AsObject

/** `checked` is the last successful run of the matching, without which nothing new can be said. */
final case class RecallNews(count: Int, items: List[RecallChange], checked: Option[String])
    derives Codec.AsObject

/** The one line that answers each question of the page. */
final case class Answers(signals: String, recalls: String, changes: String) derives Codec.AsObject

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
    setup: Setup,
    signals: Option[SignalFigures],
    changes: Option[DataChanges],
    recallNews: Option[RecallNews],
    newNotices: Option[NoticeFigures], // first seen in the last 24 hours
    yesterday: String, // what "since yesterday" compares with: 24 hours ago, UTC
    answers: Answers
) derives Codec.AsObject

/** The rules of the home page. Pure. */
object HomeRules:

  /** How many recalls the page lists one by one. */
  val Shown = 5

  /** How many changes of each kind the page lists one by one. */
  val ChangesShown = 5

  // words of reaction terms that keep their capitals
  private val Capitals: Map[String, String] = List(
    "QT",
    "HIV",
    "INR",
    "ECG",
    "EEG",
    "DNA",
    "RNA",
    "CSF",
    "COVID-19",
    "Stevens-Johnson",
    "Guillain-Barre",
    "Parkinson",
    "Parkinson's",
    "Alzheimer's",
    "Crohn's",
    "Cushing's",
    "Cushingoid",
    "Raynaud's",
    "Sjogren's",
    "Kounis",
    "Epstein-Barr",
    "Hodgkin's",
    "Kaposi's",
    "Quincke's",
    "Lyell",
    "Meniere's",
    "Basedow's",
    "Wolff-Parkinson-White",
    "Fournier's",
    "Peyronie's",
    "Dupuytren's",
    "Behcet's",
    "Reye's",
    "Brugada",
    "Fanconi",
    "Tourette's",
    "Wernicke's",
    "Korsakoff's",
    "Lennox-Gastaut",
    "Mallory-Weiss",
    "Budd-Chiari",
    "Addison's",
    "Bell's",
    "Horner's",
    "Barrett's",
    "Gilbert's",
    "Henoch-Schonlein",
    "Clostridium",
    "Clostridioides",
    "Pneumocystis",
    "Candida",
    "Aspergillus",
    "Pseudomonas",
    "Klebsiella",
    "Escherichia",
    "Staphylococcus",
    "Streptococcus",
    "Enterococcus",
    "Helicobacter",
    "Mycobacterium"
  ).map(w => w.toLowerCase -> w).toMap

  private val Lettered = "\\b(vitamin|hepatitis|factor) ([a-ek]\\d{0,2}|[ivx]+)\\b".r

  /** A reaction term, stored in capitals, as a sentence would write it. */
  def reaction(term: String): String = inSentence(term).capitalize

  /** The same inside a sentence, where only a name starts with a capital. */
  def inSentence(term: String): String =
    val words = term.trim.toLowerCase.split(" ").map(w => Capitals.getOrElse(w, w)).mkString(" ")
    Lettered.replaceAllIn(words, m => s"${m.group(1)} ${m.group(2).toUpperCase}")

  /** Why a signal stands where it does in the queue, from its tier. */
  def why(tier: Option[Int]): Option[String] = tier.collect {
    case 1 => "Important medical event"
    case 2 => "Mostly serious, and new or rising"
  }

  private def count(n: Long, one: String, many: String): String =
    String.format(java.util.Locale.US, "%,d %s", Long.box(n), if n == 1 then one else many)

  def signalsAnswer(signals: Option[SignalFigures]): String = signals match
    case None                    => "The signals could not be read."
    case Some(s) if !s.published => "Signals are not published on this installation."
    case Some(s) if !s.compared  =>
      "Not known: no signal has been compared with a drug label yet."
    case Some(s) if s.list.exists(_.covered == 0) =>
      "Not known: the signals cover none of the drugs on your list."
    case Some(s) =>
      val found =
        if s.count == 0 then "The review queue holds no reaction that is missing from its drug's label."
        else
          count(s.count, "reaction in the review queue was", "reactions in the review queue were") +
            " not found on the drug's label."
      val scope = s.list.fold("")(l =>
        s" This counts the ${count(l.covered, "drug", "drugs")} of your list that the signals cover."
      )
      val unread = s.drugsWithoutLabel
      if unread == 0 then found + scope
      else found + scope + " " + count(unread, "drug has", "drugs have") + " no label to compare with."

  val MissingShown: Int = 8

  def listed(ours: OurDrugs): ListFigures =
    ListFigures(ours.drugs.size, ours.missing.size, ours.missing.take(MissingShown), ours.ndcOnly)

  /** Days after the end of a quarter by which FDA has published the next one: a quarter of 92 days, and more
    * than three months to publish it.
    */
  val QuarterDue: Int = 200

  /** Whether FDA should have published reports newer than `quarter`, such as `2026Q3`. */
  def outdated(quarter: Option[String], today: LocalDate): Boolean = quarter.exists {
    case s"${year}Q${number}"
        if year.toIntOption.nonEmpty && number.toIntOption.exists(n => n >= 1 && n <= 4) =>
      val end = LocalDate.of(year.toInt, 1, 1).plusMonths(number.toInt * 3L).minusDays(1)
      today.isAfter(end.plusDays(QuarterDue.toLong))
    case _ => false
  }

  /** Where signals come from a file there is no change record, only the day a file was loaded. */
  def withFile(data: DataChanges, load: Option[LastLoad]): DataChanges = load match
    case Some(l) if !data.published =>
      data.copy(line =
        s"The signals file in use was made on ${l.madeAt.toLocalDate} and loaded on ${l.loadedAt.toLocalDate}. " +
          "What changed from the file before it is not listed."
      )
    case _ => data

  /** What the AI adds to the answer about signals. `found` is how many of the reactions counted there it
    * found on the label and nobody has checked, and whether it has read every label in full; none when its
    * reading could not be read.
    */
  def aiDoubts(found: Option[(Long, Boolean)]): AiDoubts = found match
    case None =>
      AiDoubts(false, 0, "The AI reading could not be read, so it is not known what the AI found.")
    case Some((n, everyLabel)) =>
      val said =
        if n == 0 then "No reaction counted here that the AI found on the label is waiting for a check."
        else
          "The AI did find " + count(n, "of those reactions", "of those reactions") + " on the label. " +
            s"Nobody has checked ${if n == 1 then "it" else "them"} yet."
      val gap = if everyLabel then "" else " The AI has not read every label in full."
      AiDoubts(true, n, said + gap)

  /** Never says that nothing is wrong: only what was matched, and when it could not be. */
  def recallsAnswer(
      recalls: Option[RecallFigures],
      matchable: Boolean,
      newestReport: Option[LocalDate],
      stale: Boolean
  ): String =
    val answer = (recalls, newestReport) match
      case (None, _)          => "Recalls could not be matched."
      case _ if !matchable    => "Nothing can be matched yet."
      case (_, None)          => "No recall data is loaded."
      case (Some(r), Some(d)) =>
        val affects = count(r.affected, "recall affects you", "recalls affect you")
        (r.affected, r.cannotTell) match
          case (0, 0) => s"No recall is waiting to be assessed or acted on. Data as of $d."
          case (0, c) =>
            "No recall is known to affect you, but " + count(c, "recall", "recalls") + " cannot be told."
          case (_, 0) => s"$affects."
          case (_, c) => s"$affects, and ${count(c, "more", "more")} cannot be told."
    if stale && matchable && newestReport.isDefined then answer + " The recall list is out of date."
    else answer

  /** What the newest data update found. `runs` are the days of the change stage, newest first: a run that
    * found nothing leaves no event, only its day.
    */
  def dataChanges(
      events: List[ChangeEvent],
      runs: List[LocalDate],
      names: Map[String, String],
      yesterday: LocalDate
  ): DataChanges =
    val found = events.headOption.map(_.runDate)
    val checked = (found.toList ++ runs).maxByOption(_.toEpochDay)
    val shown = if found == checked then events else Nil
    val before = checked.flatMap(day => runs.filter(_.isBefore(day)).maxByOption(_.toEpochDay))
    val since = before.orElse(checked.filter(_ => shown.isEmpty))
    val line = checked match
      case None                     => "No change in signals or labels has been recorded yet."
      case Some(_) if shown.isEmpty =>
        s"Signals, labels and recall data: nothing changed since ${since.fold("")(_.toString)}."
      case Some(day) if day.isBefore(yesterday) =>
        s"Signals, labels and recall data: no newer change is recorded since $day. The update of that day found:"
      case Some(day) =>
        s"Signals, labels and recall data: the data update of $day found" +
          before.fold(":")(b => s", compared with $b:")
    val kinds = List("new_signal", "signal_labeled", "label_updated", "recall_opened", "recall_closed")
    val grouped = shown.groupBy(_.kind)
    DataChanges(
      true,
      checked.map(_.toString),
      since.map(_.toString),
      kinds.flatMap(k => grouped.get(k).map(es => KindCount(k, es.size))),
      kinds.flatMap(k => grouped.getOrElse(k, Nil).take(ChangesShown)).map { e =>
        val term = Option.when(e.kind == "new_signal" || e.kind == "signal_labeled")(
          e.objectKey.split('|').lift(1)
        )
        ChangeLine(
          e.kind,
          e.objectKey,
          e.rxcui,
          e.rxcui.flatMap(names.get),
          term.flatten.map(reaction),
          e.before,
          e.after
        )
      },
      line
    )

  val NoChangeRecord: DataChanges = DataChanges(
    false,
    None,
    None,
    Nil,
    Nil,
    "No change record of signals and labels is published on this installation."
  )

  /** What the alert says happened. The words of the decisions and of the class change are kept as stored. */
  def what(objectKey: String, detail: String): String =
    val words = List(Decisions.NewStock, Decisions.NewStockSeen, Decisions.Changed, Decisions.Reopened)
    if objectKey.contains(":new:") then
      val told = words.filter(detail.contains)
      if told.isEmpty then "Open again" else told.mkString(". ")
    else if objectKey.contains(":class") then "Changed: higher class or now affected"
    else words.find(detail.startsWith(_)).getOrElse("First seen")

  /** One line for what changed since yesterday. It says "nothing changed" only when every part was read and
    * new recalls were in fact checked.
    */
  def changesAnswer(
      yesterday: LocalDateTime,
      data: Option[DataChanges],
      news: Option[RecallNews],
      notices: Option[NoticeFigures],
      stale: Boolean,
      newFile: Boolean = false
  ): String =
    val day = yesterday.toLocalDate
    val unread = data.isEmpty || news.isEmpty || notices.isEmpty
    val fresh = data.toList
      .filter(_.checked.exists(c => !LocalDate.parse(c).isBefore(day)))
      .flatMap(_.counts)
      .map(_.count)
      .sum
    // said by source: one recall can be in the data update and raise an alert, so they are not added up
    val found = List(
      (if newFile then 1 else 0, "signals file loaded", "signals files loaded"),
      (fresh, "change in the data update", "changes in the data update"),
      (news.fold(0)(_.count), "recall alert", "recall alerts"),
      (notices.fold(0)(_.count), "early notice", "early notices")
    ).collect { case (n, one, many) if n > 0 => count(n, one, many) }
    // without a successful matching run since yesterday, no new recall alert means nothing
    val unchecked = news.exists(n => !n.checked.exists(c => LocalDateTime.parse(c).isAfter(yesterday)))
    val late =
      if unchecked then
        Some(
          "new recalls have not been checked since " +
            news.flatMap(_.checked).fold("this installation started")(_.take(10))
        )
      else Option.when(stale)("the recall list has not been updated in the last 24 hours")
    if found.nonEmpty then
      found.mkString(s"Since $day: ", ", ", ".") +
        (if unread then " Part of this could not be read."
         else late.fold("")(why => s" But $why."))
    else if unread then "Part of this could not be read, so it is not known whether anything changed."
    else late.fold(s"Nothing changed since $day.")(why => s"Not known: $why.")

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
