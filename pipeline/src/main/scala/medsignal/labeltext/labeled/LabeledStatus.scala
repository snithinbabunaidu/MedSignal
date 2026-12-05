package medsignal.labeltext.labeled

import cats.kernel.BoundedSemilattice
import medsignal.clean.labels.LabelVersion
import medsignal.labeltext.sentences.Loinc
import medsignal.raw.labels.LabelSection
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.col

/** What a label says about one term, from weakest to strongest. */
sealed abstract class Evidence(val rank: Int)

object Evidence {

  /** No mention: `unlabeled`. */
  case object NotFound extends Evidence(0)

  /** Only negated mentions: `negated_only`. */
  case object NegatedOnly extends Evidence(1)

  /** At least one plain mention: `labeled`. */
  case object Listed extends Evidence(2)

  def of(negated: Boolean): Evidence = if (negated) NegatedOnly else Listed

  /** Empty is `NotFound`; combining keeps the stronger. */
  implicit val semilattice: BoundedSemilattice[Evidence] = new BoundedSemilattice[Evidence] {
    val empty: Evidence = NotFound
    def combine(x: Evidence, y: Evidence): Evidence = if (x.rank >= y.rank) x else y
  }
}

/** The five label columns of `Signal`. */
final case class StatusColumns(
    labeledStatus: String,
    decidingSetId: Option[String],
    decidingVersion: Option[Int],
    passage: Option[String],
    sectionsSearched: Seq[String]
)

/** The reference label of an ingredient: the highest version of its reference `setId`, and the searched codes
  * it has.
  */
final case class ReferenceLabelRef(rxcui: String, setId: String, version: Int, codes: Seq[String])

/** The decision of the labeled status, and how it is applied to `results.Signal`. */
object LabeledStatus {

  val Labeled: String = "labeled"
  val Unlabeled: String = "unlabeled"
  val NegatedOnly: String = "negated_only"
  val NoLabel: String = "no_label"

  val values: Set[String] = Set(Labeled, Unlabeled, NegatedOnly, NoLabel)

  /** @param reference
    *   `setId`, `version` and the searched codes present
    * @param reaction
    *   the extracted row of the term on that label version, if any
    */
  def decide(
      reference: Option[(String, Int, Seq[String])],
      reaction: Option[LabeledReaction]
  ): StatusColumns =
    reference match {
      case None                          => StatusColumns(NoLabel, None, None, None, Seq.empty)
      case Some((setId, version, codes)) =>
        val evidence = BoundedSemilattice[Evidence].combineAll(reaction.map(r => Evidence.of(r.negated)))
        val status = evidence match {
          case Evidence.Listed      => Labeled
          case Evidence.NegatedOnly => NegatedOnly
          case Evidence.NotFound    => Unlabeled
        }
        StatusColumns(status, Some(setId), Some(version), reaction.map(_.passage), codes.distinct.sorted)
    }

  def columnsOf(s: Signal): StatusColumns =
    StatusColumns(s.labeledStatus, s.decidingSetId, s.decidingVersion, s.passage, s.sectionsSearched)

  def withColumns(s: Signal, c: StatusColumns): Signal =
    s.copy(
      labeledStatus = c.labeledStatus,
      decidingSetId = c.decidingSetId,
      decidingVersion = c.decidingVersion,
      passage = c.passage,
      sectionsSearched = c.sectionsSearched
    )

  /** One reference label per `rxcui`: of the reference rows, the newest effective date, then the highest
    * version, then the smallest `setId`. Also returns the number of `rxcui`s with more than one reference
    * `setId`.
    */
  def references(versions: Dataset[LabelVersion], sections: Dataset[LabelSection])(implicit
      spark: SparkSession
  ): (Seq[ReferenceLabelRef], Long) = {
    import spark.implicits._
    val refs = versions.filter(col("isReference")).collect().toSeq
    val several = refs.groupBy(_.rxcui).count { case (_, rows) => rows.map(_.setId).distinct.size > 1 }.toLong
    val chosen = refs
      .groupBy(_.rxcui)
      .values
      .map(_.minBy(v => (-v.effectiveDate.toLocalDate.toEpochDay, -v.version, v.setId)))
      .toSeq
    val keys = chosen.map(v => (v.setId, v.version)).toSet
    val codes = sections
      .filter(col("loinc").isin(Loinc.searched: _*))
      .select("setId", "version", "loinc")
      .distinct()
      .as[(String, Int, String)]
      .collect()
      .filter { case (s, v, _) => keys.contains((s, v)) }
      .groupBy { case (s, v, _) => (s, v) }
      .view
      .mapValues(_.map(_._3).toSeq.distinct.sorted)
      .toMap
    (
      chosen.map(v =>
        ReferenceLabelRef(v.rxcui, v.setId, v.version, codes.getOrElse((v.setId, v.version), Nil))
      ),
      several
    )
  }

  /** The signal with its five columns decided, or `None` when they would not change or when the reference
    * label is not extracted yet at this extractor version (`extracted` holds the extracted (`setId`,
    * `version`) pairs).
    */
  def update(
      s: Signal,
      reference: Option[ReferenceLabelRef],
      reactions: Map[(String, Int, String), LabeledReaction],
      extracted: Set[(String, Int)]
  ): Option[Signal] =
    if (reference.exists(r => !extracted.contains((r.setId, r.version)))) None
    else {
      val columns = decide(
        reference.map(r => (r.setId, r.version, r.codes)),
        reference.flatMap(r => reactions.get((r.setId, r.version, s.term)))
      )
      if (columns == columnsOf(s)) None else Some(withColumns(s, columns))
    }

  /** Signals whose reference label is not extracted yet at this extractor version. */
  def pending(signals: Dataset[Signal], refs: Seq[ReferenceLabelRef], extracted: Set[(String, Int)]): Long = {
    val waiting = refs.filterNot(r => extracted.contains((r.setId, r.version))).map(_.rxcui)
    if (waiting.isEmpty) 0L else signals.filter(col("rxcui").isin(waiting: _*)).count()
  }

  /** Changed signals, ready to merge. */
  def changed(
      signals: Dataset[Signal],
      refs: Seq[ReferenceLabelRef],
      reactions: Seq[LabeledReaction],
      extracted: Set[(String, Int)]
  )(implicit spark: SparkSession): Dataset[Signal] = {
    import spark.implicits._
    val shared = spark.sparkContext.broadcast(
      (
        refs.map(r => r.rxcui -> r).toMap,
        reactions.map(r => (r.setId, r.version, r.term) -> r).toMap,
        extracted
      )
    )
    signals.flatMap { s =>
      val (byRxcui, byKey, done) = shared.value
      update(s, byRxcui.get(s.rxcui), byKey, done).toSeq
    }
  }
}
