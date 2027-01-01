package medsignal.signals.flags

/** A signal whose cases look like one source rather than many reports. Row of results `PairFlag`, unique on
  * (`rxcui`, `term`); only flagged signals have a row. The application shows these without ranking them.
  *
  * @param singleSender
  *   the sender of nearly all the cases, when one sender dominates
  * @param copyShare
  *   the share of the cases that carry nearly the same long reaction list, when most do
  */
final case class PairFlag(
    rxcui: String,
    term: String,
    singleSender: Option[String],
    copyShare: Option[Double]
)

/** The thresholds, read from `medsignal.signals.flags`. */
final case class FlagSettings(
    minCases: Long,
    senderShare: Double,
    minReactions: Int,
    similarity: Double,
    copyShare: Double,
    sample: Int
)
