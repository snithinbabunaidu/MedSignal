package medsignal.signals.signal

/** A formulary drug and a reaction that pass the statistical screen. Row of results `Signal`, unique on
  * (`rxcui`, `term`).
  *
  * `a`, `b`, `c`, `d` are the cells of the 2x2 table over all quarters. The score can be recomputed from the
  * row: `Score.score(rorLower, seriousShare, growth4q, growthCap)`.
  *
  * @param seriousShare
  *   the share of the `a` cases that have a serious outcome
  * @param growth4q
  *   the change in cases over the last four quarters against the four before, uncapped
  * @param firstFlaggedQuarter
  *   the first quarter at which the counts up to then pass the screen
  * @param indicationFlag
  *   the reaction is also a recorded reason for taking the drug
  * @param spikeFlag
  *   a sharp jump in one of the last four quarters
  * @param labeledStatus
  *   `no_label` here; the label stage sets it afterwards, with the four columns that follow it
  * @param triageStatus
  *   `open` here; the triage stage sets it afterwards
  */
final case class Signal(
    rxcui: String,
    term: String,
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

object Signal {
  val NoLabel: String = "no_label"
  val Open: String = "open"
}

/** The 2x2 table of one formulary drug and one reaction over all quarters, with the serious cases among `a`.
  * Not written to disk; G4 and V1 build on it.
  */
final case class PairTable(
    rxcui: String,
    term: String,
    a: Long,
    b: Long,
    c: Long,
    d: Long,
    seriousCases: Long
)
