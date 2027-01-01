package medsignal.signals.priority

/** Where a signal stands in the review queue. Row of results `Priority`, unique on (`rxcui`, `term`). Only
  * signals that can be queued have a row: not on the label, a clinical term, not a report cluster.
  *
  * @param tier
  *   1 an important medical event; 2 mostly serious and new or rising; 3 the rest
  * @param queued
  *   on the default review queue: it takes one of the places, is an important event, or is being worked on
  */
final case class Priority(rxcui: String, term: String, tier: Int, queued: Boolean)

/** The rules, read from `medsignal.signals.priority`. */
final case class PrioritySettings(seriousShare: Double, rising: Double, perRelease: Int)

/** The facts about one candidate the rules look at. */
final case class Candidate(
    rxcui: String,
    term: String,
    seriousShare: Double,
    growth4q: Double,
    firstFlaggedQuarter: Option[String],
    score: Double,
    cases: Long
)

/** The latest triage decision of a signal, with its cases when it was made. */
final case class Decided(decision: String, cases: Option[Long])

object Priority {

  /** A dismissed signal is open work again once its cases reach one and a half times, and at least 5 more
    * than, what they were at the dismissal. The application applies the same rule (`Columns.currentStatus`).
    */
  def reopened(cases: Long, atDismissal: Long): Boolean =
    cases >= atDismissal + 5 && cases * 2 >= atDismissal * 3

  /** Every candidate with its tier. A signal takes one of the `perRelease` places only while nobody has
    * decided on it: one under review or escalated stays queued without taking a place, and a dismissed one
    * leaves the queue until it reopens.
    *
    * All important events without a decision are queued. The places they leave, after those that are new or
    * rising, go to tier 2 in turns by drug: every drug's highest score, then every drug's second, and so on.
    * The unchanged important events are a backlog that triage clears once.
    *
    * @param important
    *   the important medical event terms
    * @param latest
    *   the newest quarter of the data; a signal first flagged in it is new
    * @param decided
    *   the latest decision per (`rxcui`, `term`)
    */
  def rank(
      candidates: Seq[Candidate],
      important: Set[String],
      latest: Option[String],
      s: PrioritySettings,
      decided: Map[(String, String), Decided] = Map.empty
  ): Seq[Priority] = {
    def moving(c: Candidate): Boolean =
      c.growth4q >= s.rising || latest.exists(c.firstFlaggedQuarter.contains)
    def tier(c: Candidate): Int =
      if (important(c.term)) 1 else if (c.seriousShare >= s.seriousShare && moving(c)) 2 else 3
    def open(c: Candidate): Boolean = decided.get((c.rxcui, c.term)).forall {
      case Decided("dismiss", atDismissal) => atDismissal.exists(reopened(c.cases, _))
      case _                               => false
    }
    def inProgress(c: Candidate): Boolean = decided.get((c.rxcui, c.term)).exists(_.decision != "dismiss")
    val places = s.perRelease - candidates.count(c => important(c.term) && moving(c) && open(c))
    val taken = candidates
      .filter(c => tier(c) == 2 && open(c))
      .groupBy(_.rxcui)
      .values
      .flatMap(_.sortBy(c => (-c.score, c.term)).zipWithIndex)
      .toSeq
      .sortBy { case (c, turn) => (turn, -c.score, c.rxcui, c.term) }
      .take(math.max(places, 0))
      .map { case (c, _) => (c.rxcui, c.term) }
      .toSet
    candidates.map { c =>
      val t = tier(c)
      val queued = inProgress(c) || (open(c) && (t == 1 || taken((c.rxcui, c.term))))
      Priority(c.rxcui, c.term, t, queued)
    }
  }
}
