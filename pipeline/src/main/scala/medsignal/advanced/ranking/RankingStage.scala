package medsignal.advanced.ranking

import medsignal.advanced.classeffect.ClassEffectSettings
import medsignal.advanced.interactions.{InteractionSignal, InteractionStage}
import medsignal.backtest.asof.{AsOfStage, SignalHistory}
import medsignal.common.{Cadence, Delta, RunContext, Settings, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.warnings.FdaWarning
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, count, lit, max, min, sum, when}
import org.apache.spark.storage.StorageLevel
import org.slf4j.LoggerFactory

/** The examples of one part of the split (`train`, `test` or `dropped`), with the positives by source. An
  * example that is both labeled and warned about counts in both sources.
  */
final case class PartCount(part: String, rows: Long, positives: Long, becameLabeled: Long, warned: Long)

/** One ranker on the test set.
  *
  * @param averagePrecision
  *   the PR-AUC that is reported
  * @param mllib
  *   the same area as Spark MLlib's evaluator computes it
  * @param positiveRanks
  *   the places of the test positives in this ranking, best first
  */
final case class RankerResult(
    ranker: String,
    averagePrecision: Double,
    interval: BootstrapInterval,
    mllib: Double,
    positiveRanks: Seq[Int]
)

/** What one comparison found. `rankers` is empty when the training set or the test set has no positive.
  *
  * @param examples
  *   examples kept, in every part of the split
  * @param alreadyWarned
  *   examples left out because the FDA had warned about the pair by the example's quarter
  * @param atFirstQuarter
  *   kept examples whose quarter is the first of the history: signals that were already there when the data
  *   starts
  */
final case class RankingRun(
    historyRows: Long,
    firstQuarter: String,
    lastQuarter: String,
    examples: Long,
    alreadyWarned: Long,
    atFirstQuarter: Long,
    parts: Seq[PartCount],
    positives: Seq[(String, SourcedExample)],
    rankers: Seq[RankerResult],
    coefficients: Seq[(String, Double)],
    importances: Seq[(String, Double)]
) {

  def part(name: String): PartCount = parts.find(_.part == name).getOrElse(PartCount(name, 0L, 0L, 0L, 0L))

  def prevalence: Double = {
    val test = part(TimeSplit.Test)
    if (test.rows == 0L) 0.0 else test.positives.toDouble / test.rows.toDouble
  }
}

/** Compares two Spark MLlib models with the transparent score at ranking the signals that were later labeled
  * or warned about, and appends one row per ranker to `ops.ranking_metrics`. An evaluation job: it does
  * nothing unless `medsignal.evaluation.enabled` is true.
  */
final class RankingStage extends Stage {

  import RankingStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult =
    if (!AsOfStage.evaluationEnabled) {
      log.info(s"$Name: skipped, medsignal.evaluation.enabled is not true")
      StageResult(0L, 0L, 0L)
    } else if (!Delta.exists(AsOfStage.Path)) {
      log.warn(s"$Name: results.SignalHistory does not exist; nothing to rank")
      StageResult(0L, 0L, 0L)
    } else {
      implicit val spark: SparkSession = ctx.spark
      import spark.implicits._
      val settings = RankingSettings.load(Settings.config)
      val done = evaluate(settings)
      val rows = metrics(done, ctx.runId, settings)
      log.info(s"$Name: ${countsLine(done)}")
      if (rows.isEmpty)
        log.warn(
          s"$Name: no metrics written, a PR-AUC needs a positive in the training set and in the test set"
        )
      else {
        Delta.append(rows.toDS().coalesce(1), Path)
        if (done.part(TimeSplit.Test).positives < ConclusiveFrom)
          log.warn(s"$Name: fewer than $ConclusiveFrom test positives, the comparison is not conclusive")
        rows.foreach(r => log.info(s"$Name: ${metricLine(r)}"))
      }
      StageResult(done.historyRows, done.examples, 0L)
    }
}

object RankingStage {

  val Name: String = "advanced.ranking"

  /** With fewer test positives than this the comparison is not conclusive. */
  val ConclusiveFrom: Long = 10L

  def Path: String = Tables.ops("ranking_metrics")

  private val log = LoggerFactory.getLogger(classOf[RankingStage])

  /** Builds the examples from the stored tables, splits them by time and, when both sides have a positive,
    * fits the models and scores every ranker on the test set. Nothing is written.
    */
  def evaluate(settings: RankingSettings)(implicit spark: SparkSession): RankingRun = {
    import spark.implicits._
    val history = Delta.read[SignalHistory](AsOfStage.Path)
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary")).collect().toSeq
    val warnings = Delta.readOrEmpty[FdaWarning](Tables.raw("fda_warning")).collect().toSeq
    val classRule = ClassEffectSettings.load(Settings.config).copy(countNoLabel = settings.countNoLabel)
    val (first, last) = history
      .agg(min(col("asOfQuarter")), max(col("asOfQuarter")))
      .as[(Option[String], Option[String])]
      .head()
    val firstQuarter = first.getOrElse("")
    val lastQuarter = last.getOrElse("")
    val partOf = (quarter: String) =>
      TimeSplit.part(quarter, settings.trainThrough, settings.horizonQuarters, lastQuarter)
    val sourced = Examples
      .build(history, warnings, formulary, settings.horizonQuarters, classRule)
      .persist(StorageLevel.MEMORY_AND_DISK)
    try {
      val kept = sourced.filter(s => !s.warnedBefore)
      val parts = kept
        .map(s => (partOf(s.example.quarter), s.example.label, s.becameLabeled, s.warned))
        .toDF("part", "label", "becameLabeled", "warned")
        .groupBy(col("part"))
        .agg(
          count(lit(1)),
          sum(when(col("label") > lit(0.5), lit(1L)).otherwise(lit(0L))),
          sum(when(col("becameLabeled"), lit(1L)).otherwise(lit(0L))),
          sum(when(col("warned"), lit(1L)).otherwise(lit(0L)))
        )
        .as[(String, Long, Long, Long, Long)]
        .collect()
        .toSeq
        .map { case (part, rows, positives, labeled, warned) =>
          PartCount(part, rows, positives, labeled, warned)
        }
        .sortBy(_.part)
      val positives = kept
        .filter(s => s.example.label > 0.5)
        .limit(ListedPositives)
        .collect()
        .toSeq
        .map(s => partOf(s.example.quarter) -> s)
        .sortBy { case (part, s) => (part, s.example.quarter, s.example.rxcui, s.example.term) }
      val examples = kept.map(_.example)
      val split = TimeSplit.split(examples, settings.trainThrough, settings.horizonQuarters, lastQuarter)
      val counted = RankingRun(
        history.count(),
        firstQuarter,
        lastQuarter,
        parts.map(_.rows).sum,
        sourced.filter(_.warnedBefore).count(),
        kept.filter(s => s.example.quarter == firstQuarter).count(),
        parts,
        positives,
        Seq.empty,
        Seq.empty,
        Seq.empty
      )
      val train = counted.part(TimeSplit.Train)
      val test = counted.part(TimeSplit.Test)
      Rankers
        .positiveWeight(train.positives, train.rows - train.positives)
        .filter(_ => test.positives > 0L)
        .map(weight => compared(counted, split, weight, settings))
        .getOrElse(counted)
    } finally {
      sourced.unpersist()
      ()
    }
  }

  /** Fits the models on the weighted training set and scores every ranker on the test set. */
  private def compared(counted: RankingRun, split: Split, positiveWeight: Double, settings: RankingSettings)(
      implicit spark: SparkSession
  ): RankingRun = {
    import spark.implicits._
    val train = Rankers.weighted(split.train.toDF(), positiveWeight).coalesce(Partitions).persist()
    val test = split.test.coalesce(Partitions).persist()
    try {
      val logistic = Rankers.logistic(train)
      val trees = Rankers.gbt(train, settings.seed)
      val plain = Seq(
        Rankers.Score -> Rankers.baseline(test),
        Rankers.Logistic -> Rankers.scored(logistic, test.toDF()),
        Rankers.Gbt -> Rankers.scored(trees, test.toDF())
      )
      val leaking =
        if (!Delta.exists(InteractionStage.Path)) Seq.empty
        else {
          val best = Rankers.bestInteraction(Delta.read[InteractionSignal](InteractionStage.Path)).persist()
          try {
            val features = Rankers.Features :+ Rankers.InteractionRatio
            val model = Rankers.gbt(Rankers.withInteractions(train, best), settings.seed, features)
            Seq(
              Rankers.GbtWithInteractions -> Rankers.scored(
                model,
                Rankers.withInteractions(test.toDF(), best)
              )
            )
          } finally {
            best.unpersist()
            ()
          }
        }
      val rankers = (plain ++ leaking).map { case (ranker, pairs) =>
        val precision = PrAuc.averagePrecision(pairs).getOrElse(0.0)
        RankerResult(
          ranker,
          precision,
          PrAuc
            .interval(pairs, settings.bootstrap, settings.seed)
            .getOrElse(BootstrapInterval(precision, precision, 0)),
          PrAuc.mllib(pairs.toDF("prediction", "label")),
          Rankers.positiveRanks(pairs)
        )
      }
      counted.copy(
        rankers = rankers,
        coefficients = Rankers.coefficients(logistic),
        importances = Rankers.importances(trees)
      )
    } finally {
      train.unpersist()
      test.unpersist()
      ()
    }
  }

  /** The rows of `ops.ranking_metrics` for one run; none when no ranker was scored. */
  def metrics(done: RankingRun, runId: String, settings: RankingSettings): Seq[RankingMetric] = {
    val train = done.part(TimeSplit.Train)
    val test = done.part(TimeSplit.Test)
    val ofScore = done.rankers.find(_.ranker == Rankers.Score).map(_.averagePrecision).filter(_ > 0.0)
    done.rankers.map { r =>
      RankingMetric(
        runId,
        r.ranker,
        settings.trainThrough,
        settings.horizonQuarters,
        train.rows,
        train.positives,
        test.rows,
        test.positives,
        r.averagePrecision,
        r.interval.lower,
        r.interval.upper,
        ofScore.map(r.averagePrecision / _).getOrElse(0.0),
        done.prevalence
      )
    }
  }

  def countsLine(done: RankingRun): String = {
    val shown = Seq(TimeSplit.Train, TimeSplit.Test, TimeSplit.Dropped)
      .map(done.part)
      .map(p => s"${p.part} ${p.rows} examples with ${p.positives} positives")
      .mkString(", ")
    s"${done.examples} examples from ${done.historyRows} history rows (${done.alreadyWarned} left out, already " +
      s"warned about); $shown; dropped means the outcome window crosses the cut-off or is not complete"
  }

  def metricLine(r: RankingMetric): String =
    f"${r.ranker}: PR-AUC ${r.prAuc}%.5f (${r.prAucLower}%.5f to ${r.prAucUpper}%.5f), ${r.ratioToScore}%.2f times " +
      f"the score, prevalence ${r.prevalence}%.6f, ${r.testPositives} test positives"

  /** Models are fitted on a few partitions: the examples are small and the default would mean many empty
    * tasks per boosting round.
    */
  private val Partitions: Int = 4

  /** The report lists at most this many positives. */
  private val ListedPositives: Int = 200

  private def sources(s: SourcedExample): String =
    Seq(Option.when(s.becameLabeled)("labeled"), Option.when(s.warned)("FDA warning")).flatten
      .mkString(" and ")

  /** The lines of the report for the results file. */
  def report(done: RankingRun, settings: RankingSettings, names: Map[String, String]): Seq[String] = {
    val test = done.part(TimeSplit.Test)
    val rows = metrics(done, "report", settings)
    val head = Seq(
      s"settings: horizon ${settings.horizonQuarters} quarters, train through ${settings.trainThrough}, seed " +
        s"${settings.seed}, bootstrap ${settings.bootstrap}, countNoLabel ${settings.countNoLabel}",
      s"history: ${done.historyRows} rows, ${done.firstQuarter} to ${done.lastQuarter}",
      s"examples: ${done.examples}; left out because already warned about: ${done.alreadyWarned}; examples at " +
        s"${done.firstQuarter}, the first quarter of the history: ${done.atFirstQuarter}",
      "",
      "| Part | Examples | Positives | Labeled within the horizon | FDA warning within the horizon |",
      "|---|---|---|---|---|"
    ) ++ Seq(TimeSplit.Train, TimeSplit.Test, TimeSplit.Dropped)
      .map(done.part)
      .map(p => s"| ${p.part} | ${p.rows} | ${p.positives} | ${p.becameLabeled} | ${p.warned} |")
    val listed = Seq(
      "",
      s"positives (at most $ListedPositives listed):",
      "",
      "| Part | Drug | Term | Quarter | Source |",
      "|---|---|---|---|---|"
    ) ++ done.positives.map { case (part, s) =>
      s"| $part | ${names.getOrElse(s.example.rxcui, s.example.rxcui)} | ${s.example.term} | ${s.example.quarter} | " +
        s"${sources(s)} |"
    }
    val scored =
      if (done.rankers.isEmpty)
        Seq("", "no ranker was scored: a PR-AUC needs a positive in the training set and in the test set")
      else
        Seq(
          "",
          f"prevalence in the test set: ${done.prevalence}%.6f (${test.positives} of ${test.rows})",
          if (test.positives < ConclusiveFrom)
            s"fewer than $ConclusiveFrom test positives: the comparison is not conclusive"
          else s"${test.positives} test positives",
          "",
          "| Ranker | PR-AUC | 95% interval | Resamples with a positive | Ratio to the score | MLlib areaUnderPR | " +
            "Places of the test positives |",
          "|---|---|---|---|---|---|---|"
        ) ++ done.rankers.zip(rows).map { case (r, m) =>
          f"| ${r.ranker} | ${r.averagePrecision}%.5f | ${r.interval.lower}%.5f to ${r.interval.upper}%.5f | " +
            f"${r.interval.resamples} | ${m.ratioToScore}%.2f | ${r.mllib}%.5f | " +
            s"${r.positiveRanks.take(20).mkString(", ")} of ${test.rows} |"
        } ++ Seq(
          "",
          "logistic coefficients, on standardised features:",
          "",
          "| Feature | Coefficient |",
          "|---|---|"
        ) ++
          done.coefficients.map { case (feature, value) => f"| $feature | $value%.4f |" } ++
          Seq("", "boosted trees, feature importances:", "", "| Feature | Importance |", "|---|---|") ++
          done.importances.sortBy(-_._2).map { case (feature, value) => f"| $feature | $value%.4f |" }
    head ++ listed ++ scored
  }

  /** `sbt "pipeline/runMain medsignal.advanced.ranking.RankingStage"` prints what `docs/results/V6.md`
    * reports, computed from the stored tables with the settings in force. It writes nothing.
    */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal advanced.ranking measurements")
    try {
      import spark.implicits._
      val settings = RankingSettings.load(Settings.config)
      val names =
        Delta.read[FormularyDrug](Tables.raw("formulary")).collect().map(f => f.rxcui -> f.ingredient).toMap
      val statuses = Delta
        .read[SignalHistory](AsOfStage.Path)
        .groupBy(col("labeledStatus"))
        .count()
        .as[(String, Long)]
        .collect()
        .toSeq
        .sorted
      val lines =
        Seq(
          s"labeled status of the history rows: ${statuses.map { case (s, n) => s"$s $n" }.mkString(", ")}"
        ) ++
          report(evaluate(settings), settings, names)
      println(lines.mkString("\n"))
    } finally spark.stop()
  }
}
