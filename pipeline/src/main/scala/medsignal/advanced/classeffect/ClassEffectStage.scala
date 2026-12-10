package medsignal.advanced.classeffect

import medsignal.backtest.asof.{AsOfStage, Quarters, SignalHistory}
import medsignal.clean.casedetail.{CaseDrug, CaseReaction, LargeJoins}
import medsignal.clean.cases.Case
import medsignal.common.{Cadence, Delta, RunContext, Settings, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.warnings.FdaWarning
import medsignal.signals.counts.{EventCountsStage, QuarterTotal, ReactionQuarterTotal}
import medsignal.signals.signal.{Signal, SignalStage}
import medsignal.stats.{Disproportionality, TwoByTwo}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{broadcast, col}
import org.apache.spark.storage.StorageLevel
import org.slf4j.LoggerFactory

/** What one evaluation of the class rule found.
  *
  * @param classSignals
  *   today's class signals, with `firstFlaggedQuarter` filled when the history exists
  * @param firstFlagged
  *   (class, term, quarter) for every class and term the rule ever held for; empty without the history
  * @param warnings
  *   the class-scope warnings against `firstFlagged`; empty without the history or the warning table
  * @param missing
  *   the optional tables that are not there
  */
final case class ClassEffectRun(
    signalRows: Long,
    classSignals: Seq[ClassSignal],
    firstFlagged: Option[Seq[(String, String, String)]],
    warnings: Option[Seq[ClassWarningResult]],
    missing: Seq[String]
)

/** Writes `results.ClassSignal`, and compares the class-scope FDA warnings with the class history when
  * `results.SignalHistory` and `raw.fda_warning` exist. An evaluation job: it does nothing unless
  * `medsignal.evaluation.enabled` is true.
  */
final class ClassEffectStage extends Stage {

  import ClassEffectStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  def run(ctx: RunContext): StageResult =
    if (!AsOfStage.evaluationEnabled) {
      log.info(s"$Name: skipped, medsignal.evaluation.enabled is not true")
      StageResult(0L, 0L, 0L)
    } else {
      implicit val spark: SparkSession = ctx.spark
      import spark.implicits._
      val settings = ClassEffectSettings.load(Settings.config)
      val done = LargeJoins(spark)(withCounts(settings)(counts => evaluate(counts, settings)))
      Delta.overwrite(done.classSignals.toDS().coalesce(1), Path)
      done.missing.foreach(t => log.warn(s"$Name: $t does not exist; the class history was not built"))
      log.info(s"$Name: ${summaryLine(done, settings)}")
      done.warnings.toSeq
        .flatMap(ClassWarningCheck.perWarning)
        .foreach(r => log.info(s"$Name: ${warningLine(r)}"))
      StageResult(done.signalRows, done.classSignals.length.toLong, 0L)
    }
}

object ClassEffectStage {

  val Name: String = "advanced.classeffect"

  def Path: String = Tables.results("ClassSignal")

  private val log = LoggerFactory.getLogger(classOf[ClassEffectStage])

  /** The pooled counts by quarter from the stored tables, from the first loaded FAERS quarter on, for the
    * classes that are pooled.
    */
  def counts(settings: ClassEffectSettings)(implicit spark: SparkSession): Dataset[ClassQuarterCount] = {
    import spark.implicits._
    ClassCounts.byQuarter(
      Delta.read[Case](Tables.clean("case")),
      Delta.read[CaseDrug](Tables.clean("case_drug")),
      Delta.read[CaseReaction](Tables.clean("case_reaction")),
      Delta.read[FormularyDrug](Tables.raw("formulary")).filter(f => !settings.excludes(f.drugClass)),
      Delta.read[ReactionQuarterTotal](EventCountsStage.ReactionTotalsPath),
      Delta.read[QuarterTotal](EventCountsStage.QuarterTotalsPath),
      Some(SignalStage.firstQuarter)
    )
  }

  /** Runs `body` with the pooled counts computed once and kept. */
  def withCounts[A](settings: ClassEffectSettings)(body: Dataset[ClassQuarterCount] => A)(implicit
      spark: SparkSession
  ): A = {
    val kept = counts(settings).persist(StorageLevel.MEMORY_AND_DISK_SER)
    try body(kept)
    finally {
      kept.unpersist()
      ()
    }
  }

  /** Applies the class rule to today's signals and, when the optional tables exist, to the history. Nothing
    * is written.
    */
  def evaluate(counts: Dataset[ClassQuarterCount], settings: ClassEffectSettings)(implicit
      spark: SparkSession
  ): ClassEffectRun = {
    import spark.implicits._
    val signals = Delta.read[Signal](SignalStage.Path)
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
    val current = ClassEffects.current(signals, formulary, counts, settings).collect().toSeq
    val hasHistory = Delta.exists(AsOfStage.Path)
    val hasWarnings = Delta.exists(Tables.raw("fda_warning"))
    val first =
      if (!hasHistory) None
      else
        Some(
          ClassEffects
            .firstFlagged(Delta.read[SignalHistory](AsOfStage.Path), formulary, counts, settings)
            .collect()
            .toSeq
        )
    val warnings =
      if (!hasWarnings) None
      else
        first.map(f =>
          ClassWarningCheck.checkAll(
            f,
            Delta.read[FdaWarning](Tables.raw("fda_warning")).collect().toSeq,
            formulary.collect().toSeq
          )
        )
    ClassEffectRun(
      signals.count(),
      ClassEffects
        .withFirstFlagged(current, first.getOrElse(Seq.empty))
        .sortBy(s => (s.drugClass, s.term)),
      first,
      warnings,
      Seq(
        Option.when(!hasHistory)("results.SignalHistory"),
        Option.when(!hasWarnings)("raw.fda_warning")
      ).flatten
    )
  }

  def summaryLine(done: ClassEffectRun, settings: ClassEffectSettings): String = {
    val rule =
      if (settings.countNoLabel) "candidates that are unlabeled or have no label to compare with"
      else "unlabeled candidates"
    val history = done.firstFlagged
      .map(f => s"${f.length} class and term pairs ever flagged in the history")
      .getOrElse("no history")
    val warned = done.warnings
      .map { w =>
        s"${ClassWarningCheck.flaggedBefore(w)} of ${ClassWarningCheck.perWarning(w).length} class-scope " +
          "warnings flagged before the FDA"
      }
      .getOrElse("class-scope warnings not compared")
    s"${done.classSignals.length} class signals from ${done.signalRows} signals (members: $rule, at least " +
      s"${settings.minDrugs} per class); $history; $warned"
  }

  def warningLine(r: ClassWarningResult): String =
    s"${r.warningId}: ${r.drugClass}, warned ${r.warningQuarter}, first flagged " +
      s"${r.firstFlaggedQuarter.map(q => s"$q by ${r.term}").getOrElse("never")}, lead " +
      s"${r.leadQuarters.map(_.toString).getOrElse("none")}"

  private def signalRow(s: ClassSignal, names: Map[String, String]): String =
    f"| ${s.drugClass} | ${s.term} | ${s.drugsFlagged} of ${s.drugsInClass} | " +
      f"${s.rxcuis.map(x => names.getOrElse(x, x)).mkString(", ")} | ${s.a} | ${s.b} | ${s.c} | ${s.d} | " +
      f"${s.prr}%.2f | ${s.rorLower}%.2f | ${s.firstFlaggedQuarter.getOrElse("")} |"

  private val SignalHeader: Seq[String] = Seq(
    "| Class | Term | Drugs flagged | Flagged drugs | a | b | c | d | PRR | ROR lower | First flagged |",
    "|---|---|---|---|---|---|---|---|---|---|---|"
  )

  /** The lines of one rule for the results file. */
  private def report(title: String, done: ClassEffectRun, names: Map[String, String]): Seq[String] = {
    val perClass = done.classSignals.groupBy(_.drugClass).toSeq.sortBy(_._1)
    val everFlagged = done.firstFlagged.map(_.length.toString).getOrElse("no history")
    val head = Seq(
      "",
      s"## $title",
      "",
      s"class signals today: ${done.classSignals.length}" +
        perClass.map { case (c, rows) => s"$c ${rows.length}" }.mkString(" (", ", ", ")"),
      s"class and term pairs ever flagged in the history: $everFlagged",
      "",
      "top 20 by rorLower:"
    ) ++ SignalHeader ++ done.classSignals
      .sortBy(s => (-s.rorLower, s.drugClass, s.term))
      .take(20)
      .map(signalRow(_, names))
    val warned = done.warnings.toSeq.flatMap { results =>
      Seq(
        "",
        s"class-scope warnings flagged before the FDA: ${ClassWarningCheck.flaggedBefore(results)} of " +
          s"${ClassWarningCheck.perWarning(results).length}",
        "",
        "| Warning | Class | Term | Warned | First flagged | Lead |",
        "|---|---|---|---|---|---|"
      ) ++ results
        .sortBy(r => (r.warningQuarter, r.warningId, r.term))
        .map(r =>
          s"| ${r.warningId} | ${r.drugClass} | ${r.term} | ${r.warningQuarter} | " +
            s"${r.firstFlaggedQuarter.getOrElse("")} | ${r.leadQuarters.map(_.toString).getOrElse("")} |"
        )
    }
    head ++ warned
  }

  /** For every class-scope warning and term: the first quarter the pooled table alone passed the screen, and
    * the first quarter each member drug passed it on its own counts, whatever the label said.
    */
  private def pooledAgainstMembers(counts: Dataset[ClassQuarterCount], names: Map[String, String])(implicit
      spark: SparkSession
  ): Seq[String] = {
    import spark.implicits._
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary")).collect().toSeq
    val warnings = Delta.read[FdaWarning](Tables.raw("fda_warning")).collect().toSeq
    val asked = ClassWarningCheck.checkAll(Seq.empty, warnings, formulary)
    val pairs = asked.map(r => (r.drugClass, r.term)).distinct
    val pooledRows = counts
      .join(broadcast(pairs.toDF("drugClass", "term")), Seq("drugClass", "term"))
      .as[ClassQuarterCount]
      .collect()
      .toSeq
    val latest = pooledRows.map(_.quarter).sorted.lastOption
    val members = formulary.map(f => f.rxcui -> f.drugClass).toMap
    val memberRows = Delta
      .read[SignalHistory](AsOfStage.Path)
      .join(broadcast(pairs.map(_._2).distinct.toDF("term")), Seq("term"))
      .join(broadcast(formulary.map(_.rxcui).toDF("rxcui")), Seq("rxcui"))
      .select(col("rxcui"), col("term"), col("asOfQuarter"), col("a"), col("b"), col("c"), col("d"))
      .as[(String, String, String, Long, Long, Long, Long)]
      .collect()
      .toSeq
      .filter { case (_, _, _, a, b, c, d) => Disproportionality.isCandidate(TwoByTwo(a, b, c, d)) }
    Seq(
      "",
      "## Pooled table against single drugs, by the counts alone",
      "",
      "| Warning | Class | Term | Warned | Pooled table first passes | Lead | Pooled a today | Pooled PRR today | " +
        "Member drugs first passing (quarter) |",
      "|---|---|---|---|---|---|---|---|---|"
    ) ++ asked.sortBy(r => (r.warningQuarter, r.warningId, r.term)).map { r =>
      val rows = pooledRows.filter(c => c.drugClass == r.drugClass && c.term == r.term)
      val pooledFirst = rows.filter(ClassEffects.pooledPasses).map(_.quarter).sorted.headOption
      val lead = for {
        q <- pooledFirst
        at <- Quarters.index(q)
        warned <- Quarters.index(r.warningQuarter)
      } yield warned - at
      val today = rows.find(c => latest.contains(c.quarter))
      val prr = today.flatMap(_.table).flatMap(Disproportionality.prr).map(v => f"$v%.2f").getOrElse("")
      val single = memberRows
        .filter { case (rxcui, term, _, _, _, _, _) =>
          term == r.term && members.get(rxcui).contains(r.drugClass)
        }
        .groupBy(_._1)
        .toSeq
        .map { case (rxcui, hits) => (hits.map(_._3).min, names.getOrElse(rxcui, rxcui)) }
        .sorted
        .map { case (q, name) => s"$name $q" }
        .mkString(", ")
      s"| ${r.warningId} | ${r.drugClass} | ${r.term} | ${r.warningQuarter} | ${pooledFirst.getOrElse("")} | " +
        s"${lead.map(_.toString).getOrElse("")} | ${today.map(_.classTermCases.toString).getOrElse("0")} | $prr | " +
        s"$single |"
    }
  }

  /** `sbt "pipeline/runMain medsignal.advanced.classeffect.ClassEffectStage"` prints what
    * `docs/results/V3.md` reports: the class rule as the brief states it and with `countNoLabel`, both
    * computed from the stored inputs. It writes nothing.
    */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal advanced.classeffect measurements")
    try {
      import spark.implicits._
      val settings = ClassEffectSettings.load(Settings.config)
      val names =
        Delta.read[FormularyDrug](Tables.raw("formulary")).collect().map(f => f.rxcui -> f.ingredient).toMap
      val statuses = Delta
        .read[Signal](SignalStage.Path)
        .groupBy(col("labeledStatus"))
        .count()
        .as[(String, Long)]
        .collect()
        .toSeq
        .sorted
      val stored = if (Delta.exists(Path)) Delta.read[ClassSignal](Path).count().toString else "not written"
      val lines = LargeJoins(spark) {
        withCounts(settings) { counts =>
          val pairs = counts.select(col("drugClass"), col("term")).distinct().count()
          val head = Seq(
            s"settings: minDrugs ${settings.minDrugs}, countNoLabel ${settings.countNoLabel}, excluded classes " +
              s"${settings.excludeClasses.mkString(", ")}",
            s"labeled status of today's signals: ${statuses.map { case (s, n) => s"$s $n" }.mkString(", ")}",
            s"pooled count rows: ${counts.count()} for $pairs class and term pairs, quarters " +
              s"${counts.agg(org.apache.spark.sql.functions.min(col("quarter"))).as[Option[String]].head().getOrElse("")} to " +
              s"${counts.agg(org.apache.spark.sql.functions.max(col("quarter"))).as[Option[String]].head().getOrElse("")}",
            s"results.ClassSignal as stored: $stored rows"
          )
          val strict = evaluate(counts, settings.copy(countNoLabel = false))
          val byCounts = evaluate(counts, settings.copy(countNoLabel = true))
          val extra =
            if (strict.missing.isEmpty) pooledAgainstMembers(counts, names)
            else Seq("", s"missing: ${strict.missing.mkString(", ")}")
          head ++
            report("The rule of the brief: unlabeled candidates", strict, names) ++
            report("By the counts alone: candidates that are unlabeled or have no label", byCounts, names) ++
            extra
        }
      }
      println(lines.mkString("\n"))
    } finally spark.stop()
  }
}
