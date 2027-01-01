package medsignal.labeltext.labeled

import medsignal.clean.labels.LabelVersion
import medsignal.signals.group.TermGroups
import medsignal.common.{Cadence, Delta, RunContext, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.labels.LabelSection
import medsignal.signals.signal.Signal
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{col, count, size}
import org.slf4j.LoggerFactory

/** Sets the five label columns of `results.Signal`. Runs on every cadence after `signals.signal`, which
  * rebuilds the table with default columns.
  */
final class LabeledStatusStage extends Stage {

  val name: String = "labeltext.status"

  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Weekly, Cadence.Quarterly, Cadence.Full)

  private val log = LoggerFactory.getLogger(getClass)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val v = ExtractorVersion.current()
    val signals = Delta.read[Signal](Tables.results("Signal"))
    val (refs, several) = LabeledStatus.references(
      Delta.read[LabelVersion](Tables.clean("label_version")),
      Delta.read[LabelSection](Tables.raw("label_section"))
    )
    if (several > 0L) log.warn(s"$name: $several ingredients have more than one reference setId")
    val extracted = LabeledReactionStage.extracted(v)
    val keys = refs.map(r => (r.setId, r.version)).toSet
    val reactions = TermGroups
      .load()
      .labeled(
        Delta
          .readOrEmpty[LabeledReaction](LabeledReactionStage.path)
          .filter(col("extractorVersion") === v)
          .filter(r => keys.contains((r.setId, r.version)))
      )
      .collect()
      .toSeq
    val waiting = LabeledStatus.pending(signals, refs, extracted)
    if (waiting > 0L)
      log.info(s"$name: $waiting signals wait for their reference label to be extracted at $v")
    val changed = LabeledStatus.changed(signals, refs, reactions, extracted).persist()
    try {
      val n = changed.count()
      if (n > 0L) Delta.merge(changed, Tables.results("Signal"), Seq("rxcui", "term"))
      StageResult(signals.count(), n, 0L)
    } finally {
      changed.unpersist()
      ()
    }
  }
}

/** `sbt "pipeline/runMain medsignal.labeltext.labeled.LabeledStatusStage"` prints the numbers of
  * `docs/results/L5.md` from the stored tables.
  */
object LabeledStatusStage {

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal labeled status measurements")
    import spark.implicits._
    val v = ExtractorVersion.current()
    val signals = Delta.read[Signal](Tables.results("Signal"))
    val rows = Delta.read[LabeledReaction](LabeledReactionStage.path)
    val current = rows.filter(col("extractorVersion") === v)
    val total = signals.count()
    println(s"extractor version             $v")
    println(s"label versions extracted      ${LabeledReactionStage.extracted(v).size}")
    println(s"LabeledReaction rows (all)    ${rows.count()}")
    println(s"LabeledReaction rows (current) ${current.count()}")
    val negated = current.filter(col("negated")).count()
    println(
      f"negated share                 ${100.0 * negated / math.max(current.count(), 1L)}%.2f%% ($negated)"
    )
    println(s"signals                       $total")
    println("status counts:")
    signals
      .groupBy("labeledStatus")
      .agg(count("*").as("n"))
      .orderBy("labeledStatus")
      .collect()
      .foreach(r => println(s"  $r"))
    val traceable = signals
      .filter(
        (col("labeledStatus").isin(LabeledStatus.Labeled, LabeledStatus.NegatedOnly) && col(
          "passage"
        ).isNotNull) ||
          (col("labeledStatus") === LabeledStatus.Unlabeled && size(col("sectionsSearched")) > 0) ||
          col("labeledStatus") === LabeledStatus.NoLabel
      )
      .count()
    println(
      f"traceable (criterion 6)       $traceable of $total (${100.0 * traceable / math.max(total, 1L)}%.2f%%)"
    )
    println(
      s"statuses outside the four     ${signals.filter(!col("labeledStatus").isin(LabeledStatus.values.toSeq: _*)).count()}"
    )
    println("ten labeled passages (by rxcui, term):")
    signals
      .filter(col("labeledStatus") === LabeledStatus.Labeled)
      .orderBy(col("score").desc)
      .select("rxcui", "term", "decidingSetId", "passage")
      .as[(String, String, Option[String], Option[String])]
      .take(10)
      .foreach { case (r, t, s, p) =>
        println(s"  $r | $t | ${s.getOrElse("")} | ${p.getOrElse("").take(160)}")
      }
    spark.stop()
  }
}
