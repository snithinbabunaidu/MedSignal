package medsignal.api.insights

import io.circe.Codec

/** How many signals carry one status value (a labeled status or a triage status). */
final case class StatusCount(status: String, signals: Long) derives Codec.AsObject

/** Open recalls of formulary drugs in one FDA classification. */
final case class RecallClassCount(classification: String, recalls: Long) derives Codec.AsObject

/** The published reporting rates: how many signals have a row, how many of those have a rate, and the years
  * the rates are for.
  */
final case class ExposureCoverage(
    signals: Long,
    withRate: Long,
    firstYear: Option[Int],
    lastYear: Option[Int]
) derives Codec.AsObject

/** The published trial evidence: drug and reaction pairs, the drugs they belong to, and how many signals have
  * a pair under the same term.
  */
final case class TrialCoverage(pairs: Long, drugs: Long, signalsWithEvidence: Long) derives Codec.AsObject

/** The headline counts of the Insights page. `triage` uses the current status, which includes decisions made
  * since the last publish. `recalls`, `exposure` and `trials` are absent when their table is not published.
  */
final case class Overview(
    drugs: Long,
    drugClasses: Long,
    drugsWithSignals: Long,
    signals: Long,
    reactions: Long,
    spikeFlagged: Long,
    indicationFlagged: Long,
    labeled: List[StatusCount],
    triage: List[StatusCount],
    recallsPublished: Option[Long],
    openRecalls: List[RecallClassCount],
    exposure: Option[ExposureCoverage],
    trials: Option[TrialCoverage],
    publishedAt: Option[String]
) derives Codec.AsObject

/** One drug class: its drugs, its signals, and how many of the signals are not on the label, still open and
  * flagged as a spike.
  */
final case class ClassInsight(
    drugClass: Option[String],
    drugs: Long,
    signals: Long,
    unlabeled: Long,
    open: Long,
    spikeFlagged: Long
) derives Codec.AsObject

/** One drug with its number of signals and its highest score. */
final case class DrugInsight(
    rxcui: String,
    name: String,
    drugClass: Option[String],
    signals: Long,
    unlabeled: Long,
    topScore: Option[Double]
) derives Codec.AsObject

/** One reaction term: for how many drugs it is a signal, and the cases behind those signals. */
final case class ReactionInsight(term: String, drugs: Long, cases: Long) derives Codec.AsObject

/** Signals first flagged in one quarter. */
final case class QuarterSignals(quarter: String, signals: Long) derives Codec.AsObject

/** The cases behind the signals in one quarter. A report that names several signalled reactions is counted
  * once for each.
  */
final case class QuarterCases(quarter: String, cases: Long, seriousCases: Long, deathCases: Long)
    derives Codec.AsObject

/** Signals whose share of serious reports lies in `[fromPercent, toPercent)`; the last band includes 100. */
final case class SeriousBand(fromPercent: Int, toPercent: Int, signals: Long) derives Codec.AsObject
