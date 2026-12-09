package medsignal.backtest.asof

import medsignal.clean.casedetail.CaseIndication
import medsignal.clean.labels.LabelVersion
import medsignal.labeltext.labeled.{LabeledReaction, LabeledStatus}
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{AdverseEventStat, DrugQuarterTotal, QuarterTotal, ReactionQuarterTotal}
import medsignal.signals.signal.{PairTable, PairTables, Signal, SignalBuilder, SignalSettings}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.col

/** A row of `clean.case_indication` with the quarter its case was first received. */
final case class DatedIndication(caseid: Long, rxcui: String, term: String, quarter: String)

/** The count tables over all quarters, and the indications with their quarters. */
final case class CountInputs(
    stats: Dataset[AdverseEventStat],
    drugTotals: Dataset[DrugQuarterTotal],
    reactionTotals: Dataset[ReactionQuarterTotal],
    quarterTotals: Dataset[QuarterTotal],
    indications: Dataset[DatedIndication],
    formulary: Dataset[FormularyDrug]
)

/** Everything the labeled status is decided from.
  *
  * @param versions
  *   every label version, with today's `isReference`
  * @param sections
  *   the label sections; only `setId`, `version` and `loinc` are read
  * @param reactions
  *   the extracted reactions of the current extractor version
  * @param extracted
  *   the (`setId`, `version`) pairs extracted at that version
  */
final case class LabelInputs(
    versions: Seq[LabelVersion],
    sections: Dataset[LabelSection],
    reactions: Dataset[LabeledReaction],
    extracted: Set[(String, Int)]
)

/** Builds the signals of one quarter by calling the functions the live pipeline uses, on inputs cut off at
  * that quarter. Nothing is written and no live table is touched.
  */
object AsOfSignals {

  /** The 2x2 table of every formulary drug and reaction from the counts up to `q`. The counts are the stored
    * count tables filtered to `quarter <= q`: counts add up across quarters, so the count as of a quarter is
    * the sum of its prefix, and the cases, drugs and reactions need not be joined again for every quarter.
    */
  def pairTables(q: String, in: CountInputs): Dataset[PairTable] =
    PairTables.build(
      AsOfInputs.upTo(in.stats, q),
      AsOfInputs.upTo(in.drugTotals, q),
      AsOfInputs.upTo(in.reactionTotals, q),
      AsOfInputs.upTo(in.quarterTotals, q),
      in.formulary
    )

  /** The signals from the counts up to `q`, built by the function the live signal stage uses. */
  def signals(q: String, in: CountInputs, settings: SignalSettings, firstQuarter: String): Dataset[Signal] = {
    import in.stats.sparkSession.implicits._
    val indications =
      AsOfInputs.upTo(in.indications, q).select(col("caseid"), col("rxcui"), col("term")).as[CaseIndication]
    SignalBuilder.build(
      pairTables(q, in),
      AsOfInputs.upTo(in.stats, q),
      AsOfInputs.upTo(in.drugTotals, q),
      AsOfInputs.upTo(in.reactionTotals, q),
      AsOfInputs.upTo(in.quarterTotals, q),
      indications,
      settings,
      firstQuarter
    )
  }

  /** The signals with the labeled status decided from the label versions in effect at the end of `q`. A drug
    * with no label by then, or whose label as of then is not extracted, keeps `no_label`.
    */
  def labeled(signals: Dataset[Signal], q: String, labels: LabelInputs)(implicit
      spark: SparkSession
  ): Dataset[Signal] = {
    import spark.implicits._
    val versions = AsOfInputs.labelVersions(labels.versions, q)
    if (versions.isEmpty) signals
    else {
      val (references, _) = LabeledStatus.references(versions.toDS(), labels.sections)
      val keys = references.map(r => (r.setId, r.version)).toSet
      val reactions = labels.reactions.filter(r => keys((r.setId, r.version))).collect().toSeq
      val shared = spark.sparkContext.broadcast(
        (
          references.map(r => r.rxcui -> r).toMap,
          reactions.map(r => (r.setId, r.version, r.term) -> r).toMap,
          labels.extracted
        )
      )
      signals.map { s =>
        val (byRxcui, byKey, done) = shared.value
        LabeledStatus.update(s, byRxcui.get(s.rxcui), byKey, done).getOrElse(s)
      }
    }
  }

  /** The history rows of quarter `q`. Without `labels` every row keeps `no_label`. */
  def build(
      q: String,
      in: CountInputs,
      labels: Option[LabelInputs],
      settings: SignalSettings,
      firstQuarter: String
  )(implicit spark: SparkSession): Dataset[SignalHistory] = {
    import spark.implicits._
    val counted = signals(q, in, settings, firstQuarter)
    labels.map(labeled(counted, q, _)).getOrElse(counted).map(s => SignalHistory.fromSignal(s, q))
  }
}
