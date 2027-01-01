package medsignal.backtest.asof

import medsignal.clean.casedetail.{CaseIndication, LargeJoins}
import medsignal.clean.cases.{Case, CaseStage}
import medsignal.clean.labels.{LabelVersion, LabelVersionStage}
import medsignal.signals.group.TermGroups
import medsignal.common.{Cadence, Delta, RunContext, Settings, SparkSessions, Stage, StageResult, Tables}
import medsignal.labeltext.labeled.{ExtractorVersion, LabeledReaction, LabeledReactionStage}
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{
  AdverseEventStat,
  DrugQuarterTotal,
  EventCountsStage,
  QuarterTotal,
  ReactionQuarterTotal
}
import medsignal.signals.signal.{Signal, SignalSettings, SignalStage}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{broadcast, col, lit}
import org.apache.spark.storage.StorageLevel
import org.slf4j.LoggerFactory

/** One quarter of the rebuild: its rows and how long it took. */
final case class QuarterBuilt(quarter: String, rows: Long, seconds: Double)

/** Rebuilds the signal list as of the end of every quarter into `results.SignalHistory`. An evaluation job:
  * it does nothing unless `medsignal.evaluation.enabled` is true, so the rebuilds do not count against the
  * time of a normal full run.
  */
final class AsOfStage extends Stage {

  import AsOfStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult =
    if (!evaluationEnabled) {
      log.info(s"$Name skipped (evaluation disabled)")
      StageResult(0L, 0L, 0L)
    } else LargeJoins(ctx.spark)(rebuild(ctx.spark))
}

object AsOfStage {

  val Name: String = "backtest.asof"

  def Path: String = Tables.results("SignalHistory")

  private val log = LoggerFactory.getLogger(classOf[AsOfStage])

  def evaluationEnabled: Boolean = {
    val key = "medsignal.evaluation.enabled"
    val config = Settings.config
    config.hasPath(key) && config.getBoolean(key)
  }

  private def optional(key: String): Option[String] = {
    val config = Settings.config
    if (config.hasPath(key)) Some(config.getString(key)).filter(_.nonEmpty) else None
  }

  /** The quarters to build: from `medsignal.backtest.fromQuarter` to `medsignal.backtest.toQuarter`. Without
    * the keys, from the first loaded FAERS quarter (earlier quarters are incomplete and are folded into it)
    * to the latest quarter that has cases.
    */
  def quarters(latest: String, firstLoaded: String): Seq[String] =
    Quarters.range(
      optional("medsignal.backtest.fromQuarter").getOrElse(firstLoaded),
      optional("medsignal.backtest.toQuarter").getOrElse(latest)
    )

  /** The count tables as stored, and the indications of formulary drugs with the quarter of their case. */
  def countInputs(implicit spark: SparkSession): CountInputs = {
    import spark.implicits._
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
    val indications = TermGroups
      .load()
      .apply(Delta.read[CaseIndication](Tables.clean("case_indication")))
      .join(broadcast(formulary.select(col("rxcui")).distinct()), Seq("rxcui"), "left_semi")
      .join(Delta.read[Case](CaseStage.path).select(col("caseid"), col("quarter")), Seq("caseid"))
      .select(col("caseid"), col("rxcui"), col("term"), col("quarter"))
      .as[DatedIndication]
    CountInputs(
      Delta.read[AdverseEventStat](EventCountsStage.StatsPath),
      Delta.read[DrugQuarterTotal](EventCountsStage.DrugTotalsPath),
      Delta.read[ReactionQuarterTotal](EventCountsStage.ReactionTotalsPath),
      Delta.read[QuarterTotal](EventCountsStage.QuarterTotalsPath),
      indications,
      formulary
    )
  }

  /** The label inputs, when this machine has the label tables; otherwise every history row keeps `no_label`.
    * Of the sections only the codes are kept: the text is not needed to decide a status.
    */
  def labelInputs(implicit spark: SparkSession): Option[LabelInputs] = {
    import spark.implicits._
    val paths = Seq(LabelVersionStage.path, LabeledReactionStage.path, Tables.raw("label_section"))
    if (!paths.forall(Delta.exists)) {
      log.warn(s"$Name: no label tables here; every row of the history keeps no_label")
      None
    } else {
      val version = ExtractorVersion.current()
      val codes = Delta
        .read[LabelSection](Tables.raw("label_section"))
        .select(col("setId"), col("version"), col("loinc"))
        .distinct()
        .as[(String, Int, String)]
        .map { case (setId, v, loinc) =>
          LabelSection(setId, v, "", "", Seq.empty, isBrand = false, loinc, None, "")
        }
      Some(
        LabelInputs(
          Delta.read[LabelVersion](LabelVersionStage.path).collect().toSeq,
          codes,
          TermGroups
            .load()
            .labeled(
              Delta
                .read[LabeledReaction](LabeledReactionStage.path)
                .filter(col("extractorVersion") === lit(version))
            ),
          LabeledReactionStage.extracted(version)
        )
      )
    }
  }

  private def timed[A](body: => A): (A, Double) = {
    val started = System.nanoTime()
    val result = body
    (result, (System.nanoTime() - started) / 1e9)
  }

  /** Builds and writes one quarter. Writing with the partition column replaces only that quarter, so a second
    * run cannot duplicate rows.
    */
  def buildQuarter(
      q: String,
      in: CountInputs,
      labels: Option[LabelInputs],
      settings: SignalSettings,
      firstQuarter: String
  )(implicit spark: SparkSession): QuarterBuilt = {
    val (rows, seconds) = timed {
      val built = AsOfSignals.build(q, in, labels, settings, firstQuarter).coalesce(1).persist()
      try {
        Delta.overwrite(built, Path, Seq("asOfQuarter"))
        built.count()
      } finally {
        built.unpersist()
        ()
      }
    }
    log.info(f"$Name: $q: $rows rows, $seconds%.1f s")
    QuarterBuilt(q, rows, seconds)
  }

  /** Every quarter in order, with the inputs read once and kept. */
  def rebuildAll(implicit spark: SparkSession): Seq[QuarterBuilt] = {
    import spark.implicits._
    val settings = SignalSettings.load(Settings.config)
    val counts = countInputs
    val kept = counts.copy(
      stats = counts.stats.persist(),
      drugTotals = counts.drugTotals.persist(),
      reactionTotals = counts.reactionTotals.persist(),
      quarterTotals = counts.quarterTotals.persist(),
      indications = counts.indications.persist(StorageLevel.MEMORY_AND_DISK_SER)
    )
    val labels =
      labelInputs.map(l => l.copy(sections = l.sections.persist(), reactions = l.reactions.persist()))
    try {
      val latest = kept.quarterTotals.map(_.quarter).collect().sorted.lastOption
      latest.toSeq
        .flatMap(quarters(_, SignalStage.firstQuarter))
        .map(q => buildQuarter(q, kept, labels, settings, SignalStage.firstQuarter))
    } finally {
      Seq(kept.stats, kept.drugTotals, kept.reactionTotals, kept.quarterTotals, kept.indications)
        .foreach(_.unpersist())
      labels.foreach { l =>
        l.sections.unpersist()
        l.reactions.unpersist()
      }
    }
  }

  private def rebuild(implicit spark: SparkSession): StageResult = {
    import spark.implicits._
    val built = rebuildAll
    val seconds = built.map(_.seconds).sum
    log.info(f"$Name: ${built.length} quarters, ${built.map(_.rows).sum} rows, $seconds%.0f s")
    val casesAtEnd = built.lastOption
      .map(b => AsOfInputs.cases(Delta.read[Case](CaseStage.path), b.quarter).count())
      .getOrElse(0L)
    StageResult(casesAtEnd, if (built.isEmpty) 0L else Delta.read[SignalHistory](Path).count(), 0L)
  }

  /** The columns the newest quarter of the history must share with today's `results.Signal`. */
  private def comparable(rows: Dataset[_]) =
    rows.select(col("rxcui"), col("term"), col("a"), col("b"), col("c"), col("d"), col("labeledStatus"))

  /** Rows only in the newest quarter of the history, and rows only in today's signals. Both are 0 when the
    * as-of filters are right.
    */
  def differences(history: Dataset[SignalHistory], today: Dataset[Signal], latest: String): (Long, Long) = {
    val newest = comparable(history.filter(col("asOfQuarter") === latest))
    val now = comparable(today)
    (newest.except(now).count(), now.except(newest).count())
  }

  /** `sbt "pipeline/runMain medsignal.backtest.asof.AsOfStage"` prints what `docs/results/V1.md` reports
    * about the stored table.
    */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal backtest.asof measurements")
    try {
      import spark.implicits._
      val history = Delta.read[SignalHistory](Path)
      val perQuarter =
        history.groupBy(col("asOfQuarter")).count().as[(String, Long)].collect().toSeq.sortBy(_._1)
      val keys = history.select(col("rxcui"), col("term"), col("asOfQuarter")).distinct().count()
      val cases = Delta.read[Case](CaseStage.path)
      val (allCases, followedUp) = (cases.count(), cases.filter(col("caseversion") > 1).count())
      val latest = perQuarter.lastOption.map(_._1).getOrElse("")
      val (onlyHistory, onlyToday) = differences(history, Delta.read[Signal](SignalStage.Path), latest)
      val statuses = history
        .filter(col("asOfQuarter") === latest)
        .groupBy(col("labeledStatus"))
        .count()
        .as[(String, Long)]
        .collect()
        .toSeq
        .sorted
      val lines = Seq(
        s"quarters: ${perQuarter.length}, from ${perQuarter.headOption.map(_._1).getOrElse("")} to $latest",
        s"rows: ${perQuarter.map(_._2).sum}; distinct (rxcui, term, asOfQuarter): $keys",
        s"rows in the first quarter: ${perQuarter.headOption.map(_._2).getOrElse(0L)}; in the last: " +
          s"${perQuarter.lastOption.map(_._2).getOrElse(0L)}",
        s"newest quarter against results.Signal: $onlyHistory rows only in the history, $onlyToday only in Signal",
        s"labeled status in the newest quarter: ${statuses.map { case (s, n) => s"$s $n" }.mkString(", ")}",
        f"cases with caseversion above 1: $followedUp of $allCases (${100.0 * followedUp / math.max(allCases, 1L)}%.2f%%)",
        "",
        "| Quarter | Rows |",
        "|---|---|"
      ) ++ perQuarter.map { case (q, n) => s"| $q | $n |" }
      println(lines.mkString("\n"))
    } finally spark.stop()
  }
}
