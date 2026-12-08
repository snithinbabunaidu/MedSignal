package medsignal.backtest.asof

import medsignal.signals.signal.Signal

/** The signal list as it would have looked at the end of one quarter. Row of `results.SignalHistory`,
  * partitioned by `asOfQuarter`, unique on (`rxcui`, `term`, `asOfQuarter`).
  *
  * The columns are those of `Signal`, computed only from the cases first received by the quarter and the
  * label versions in effect at its end. `triageStatus` is always `open`: triage is not replayed.
  */
final case class SignalHistory(
    rxcui: String,
    term: String,
    asOfQuarter: String,
    a: Long,
    b: Long,
    c: Long,
    d: Long,
    prr: Double,
    chiSquare: Double,
    ror: Double,
    rorLower: Double,
    rorUpper: Double,
    seriousShare: Double,
    growth4q: Double,
    score: Double,
    firstFlaggedQuarter: Option[String],
    indicationFlag: Boolean,
    spikeFlag: Boolean,
    labeledStatus: String,
    decidingSetId: Option[String],
    decidingVersion: Option[Int],
    passage: Option[String],
    sectionsSearched: Seq[String],
    triageStatus: String
)

object SignalHistory {

  def fromSignal(s: Signal, asOfQuarter: String): SignalHistory =
    SignalHistory(
      s.rxcui,
      s.term,
      asOfQuarter,
      s.a,
      s.b,
      s.c,
      s.d,
      s.prr,
      s.chiSquare,
      s.ror,
      s.rorLower,
      s.rorUpper,
      s.seriousShare,
      s.growth4q,
      s.score,
      s.firstFlaggedQuarter,
      s.indicationFlag,
      s.spikeFlag,
      s.labeledStatus,
      s.decidingSetId,
      s.decidingVersion,
      s.passage,
      s.sectionsSearched,
      Signal.Open
    )
}
