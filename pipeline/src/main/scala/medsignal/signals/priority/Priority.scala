package medsignal.signals.priority

/** Where a signal stands in the review queue. Row of results `Priority`, unique on (`rxcui`, `term`). Only
  * signals that can be queued have a row: not on the label, a clinical term, not a report cluster.
  *
  * @param tier
  *   1 an important medical event; 2 mostly serious and new or rising; 3 the rest
  * @param queued
  *   on the default review queue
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
    score: Double
)

object Priority {

  /** Every candidate with its tier. All important events are queued. The other queued signals are the highest
    * scoring of tier 2, as many as `perRelease` leaves after the important events that are new or rising: the
    * unchanged important events are a backlog that triage clears once.
    *
    * @param important
    *   the important medical event terms
    * @param latest
    *   the newest quarter of the data; a signal first flagged in it is new
    */
  def rank(
      candidates: Seq[Candidate],
      important: Set[String],
      latest: Option[String],
      s: PrioritySettings
  ): Seq[Priority] = {
    def moving(c: Candidate): Boolean =
      c.growth4q >= s.rising || latest.exists(c.firstFlaggedQuarter.contains)
    def tier(c: Candidate): Int =
      if (important(c.term)) 1 else if (c.seriousShare >= s.seriousShare && moving(c)) 2 else 3
    val places = s.perRelease - candidates.count(c => important(c.term) && moving(c))
    val taken = candidates
      .filter(tier(_) == 2)
      .sortBy(c => (-c.score, c.rxcui, c.term))
      .take(math.max(places, 0))
      .map(c => (c.rxcui, c.term))
      .toSet
    candidates.map { c =>
      val t = tier(c)
      Priority(c.rxcui, c.term, t, t == 1 || taken((c.rxcui, c.term)))
    }
  }
}
