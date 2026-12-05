package medsignal.signals.shrinkage

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.time.LocalDate

import medsignal.clean.casedetail.LargeJoins
import medsignal.common.{Delta, Settings, SparkSessions, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{EventCountsStage, QuarterTotal}
import medsignal.signals.signal.{Signal, SignalStage}
import org.apache.spark.sql.SparkSession

/** Compares three rankings of the signals and writes the measured part of `docs/results/G4.md`. An analysis
  * job, not a stage: it writes no table and is not registered.
  *
  * `sbt "pipeline/runMain medsignal.signals.shrinkage.ShrinkageComparisonJob <output file>"`
  */
object ShrinkageComparisonJob {

  /** The pairs whose place in each ranking is shown: the textbook signal of the project. */
  private val ReferenceDrugs = Set("canagliflozin", "dapagliflozin", "empagliflozin")
  private val ReferenceTerm = "DIABETIC KETOACIDOSIS"

  def main(args: Array[String]): Unit = args.headOption match {
    case None =>
      System.err.println("usage: ShrinkageComparisonJob <output file>")
      sys.exit(1)
    case Some(output) =>
      implicit val spark: SparkSession = SparkSessions.create("medsignal shrinkage comparison")
      try {
        val text = LargeJoins(spark)(report())
        Files.write(Paths.get(output), text.getBytes(UTF_8))
        println(s"wrote $output")
      } finally spark.stop()
  }

  /** The comparison as Markdown. */
  def report()(implicit spark: SparkSession): String = {
    import spark.implicits._
    val k = Settings.int("medsignal.shrinkage.topK", 100)
    val below = Settings.int("medsignal.shrinkage.smallCountBelow", 5).toLong

    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
    val names = formulary.collect().map(f => f.rxcui -> f.ingredient).toMap
    val signals = Delta.read[Signal](SignalStage.Path)
    val quarters = Delta.read[QuarterTotal](EventCountsStage.QuarterTotalsPath).collect().toSeq
    val warningsPath = Tables.raw("fda_warning")
    val warnings =
      if (Delta.exists(warningsPath))
        Some(ShrinkageRanking.warningPairs(spark.read.format("delta").load(warningsPath), formulary))
      else None

    // every pair of each ranking, so that the place of any pair can be looked up
    val everything = Int.MaxValue
    val full = Seq(
      "score" -> ShrinkageRanking.byScore(signals, everything),
      "rorLower" -> ShrinkageRanking.byRorLower(signals, everything),
      "ic025" -> ShrinkageRanking.byIc025(SignalStage.pairTables, everything)
    )
    val top = full.map { case (name, list) => name -> list.take(k) }

    def name(r: Ranked): String = names.getOrElse(r.rxcui, r.rxcui)
    def cell(r: Option[Ranked]): String =
      r.map(x => f"${name(x)}, ${x.term} (a=${x.a}, ${x.value}%.2f)").getOrElse("")

    val perList = top.zip(full).map { case ((label, list), (_, all)) =>
      val hit = warnings.map(w => RankingComparison.warningsHit(list, w).toString).getOrElse("not available")
      f"| $label | ${all.length} | ${RankingComparison.medianCases(list)}%.1f | " +
        f"${RankingComparison.smallCountShare(list, below) * 100}%.0f%% | $hit |"
    }
    val pairwise = for {
      (x, i) <- top.zipWithIndex
      (y, j) <- top.zipWithIndex
      if i < j
    } yield {
      val rho = RankingComparison.spearman(x._2, y._2).map(v => f"$v%.2f").getOrElse("undefined")
      f"| ${x._1} and ${y._1} | ${RankingComparison.overlap(x._2, y._2)} | " +
        f"${RankingComparison.jaccard(x._2, y._2)}%.2f | $rho |"
    }
    val sideBySide = (0 until 20).map { i =>
      s"| ${i + 1} | ${top.map { case (_, list) => cell(list.lift(i)) }.mkString(" | ")} |"
    }
    val reference = signals
      .collect()
      .toSeq
      .filter(s => s.term == ReferenceTerm && ReferenceDrugs(names.getOrElse(s.rxcui, "")))
      .sortBy(s => names.getOrElse(s.rxcui, ""))
      .map { s =>
        val places = full.map { case (_, all) =>
          all
            .find(_.pair == ((s.rxcui, s.term)))
            .map(r => s"${r.rank} of ${all.length}")
            .getOrElse("not in it")
        }
        s"| ${names.getOrElse(s.rxcui, s.rxcui)} | ${s.term} | ${s.a} | ${places.mkString(" | ")} |"
      }
    def listOnly(x: Seq[Ranked], y: Seq[Ranked]): Seq[String] =
      RankingComparison
        .onlyIn(x, y)
        .map(r => f"| ${r.rank} | ${name(r)} | ${r.term} | ${r.a} | ${r.value}%.2f |")
    val score = top.head._2
    val ic025 = top.last._2

    (Seq(
      s"Run on ${LocalDate.now()}. Data: ${quarters.map(_.cases).sum} cases in ${quarters.length} quarters, " +
        s"${quarters.map(_.quarter).min} to ${quarters.map(_.quarter).max}. Top $k of each ranking; a small-count " +
        s"pair has fewer than $below cases.",
      "",
      s"| Ranking | Pairs ranked | Median a in the top $k | Share of the top $k with a < $below | Known warnings in the top $k |",
      "|---|---|---|---|---|"
    ) ++ perList ++ Seq(
      "",
      s"| Rankings | Pairs in both top $k | Jaccard | Spearman over the common pairs |",
      "|---|---|---|---|"
    ) ++ pairwise ++ Seq(
      "",
      "Where the reference pairs stand in each full ranking:",
      "",
      "| Drug | Term | a | By score | By rorLower | By ic025 |",
      "|---|---|---|---|---|---|"
    ) ++ reference ++ Seq(
      "",
      "The 20 highest of each ranking (drug, term, cases, value):",
      "",
      "| Rank | score | rorLower | ic025 |",
      "|---|---|---|---|"
    ) ++ sideBySide ++ Seq(
      "",
      s"In the top $k by score but not by ic025 (${RankingComparison.onlyIn(score, ic025).length} pairs):",
      "",
      "| Rank by score | Drug | Term | a | Score |",
      "|---|---|---|---|---|"
    ) ++ listOnly(score, ic025) ++ Seq(
      "",
      s"In the top $k by ic025 but not by score (${RankingComparison.onlyIn(ic025, score).length} pairs):",
      "",
      "| Rank by ic025 | Drug | Term | a | IC025 |",
      "|---|---|---|---|---|"
    ) ++ listOnly(ic025, score)).mkString("\n") + "\n"
  }
}
