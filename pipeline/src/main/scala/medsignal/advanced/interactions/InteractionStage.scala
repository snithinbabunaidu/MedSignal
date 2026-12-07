package medsignal.advanced.interactions

import medsignal.clean.casedetail.{CaseDrug, CaseReaction, LargeJoins}
import medsignal.common.{Cadence, Delta, RunContext, Settings, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{
  AdverseEventStat,
  DrugQuarterTotal,
  EventCountsStage,
  QuarterTotal,
  ReactionQuarterTotal
}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.slf4j.LoggerFactory

/** The graph search: the edges it searched, the triangles it found, and how long graph, search and count
  * took.
  */
final case class GraphRun(edges: Long, triangles: Long, seconds: Double)

/** What the join version wrote and how long building and writing took; and the graph search, when it ran. */
final case class InteractionRun(
    caseDrugRows: Long,
    interactionRows: Long,
    joinSeconds: Double,
    joinCandidates: Long,
    graph: Option[GraphRun]
)

/** Builds `results.InteractionSignal` with the self-join, finds the candidates a second time with the
  * GraphFrames motif, and fails when the two disagree. An evaluation job: it does nothing unless
  * `medsignal.evaluation.enabled` is true.
  */
final class InteractionStage extends Stage {

  import InteractionStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult =
    if (!InteractionSettings.evaluationEnabled(Settings.config)) {
      log.info(s"$Name: skipped, medsignal.evaluation.enabled is not true")
      StageResult(0L, 0L, 0L)
    } else {
      val done = LargeJoins(ctx.spark)(build(ctx.spark))
      log.info(
        f"$Name: join version: ${done.interactionRows} rows, ${done.joinCandidates} candidates, " +
          f"${done.joinSeconds}%.1f s (build and write)"
      )
      done.graph match {
        case Some(g) =>
          log.info(
            f"$Name: motif version: ${g.edges} edges, ${g.triangles} triangles, " +
              f"${g.seconds}%.1f s (graph, search and count)"
          )
        case None =>
          log.info(s"$Name: motif version not run (medsignal.interactions.compareWithMotif is false)")
      }
      StageResult(done.caseDrugRows, done.interactionRows, 0L)
    }
}

object InteractionStage {

  val Name: String = "advanced.interactions"

  def Path: String = Tables.results("InteractionSignal")

  private val log = LoggerFactory.getLogger(classOf[InteractionStage])

  private def timed[A](body: => A): (A, Double) = {
    val started = System.nanoTime()
    val result = body
    (result, (System.nanoTime() - started) / 1e9)
  }

  private type Key = (String, String, String)

  /** The candidates of the stored table by the join version's rule. */
  def joinKeys(signals: Dataset[InteractionSignal]): Set[Key] = {
    import signals.sparkSession.implicits._
    Interactions.candidates(signals).map(s => (s.rxcuiA, s.rxcuiB, s.term)).collect().toSet
  }

  /** The candidates of the stored table by the motif search, with the number of edges searched. */
  def graphKeys(signals: Dataset[InteractionSignal], formulary: Dataset[FormularyDrug]): (Set[Key], Long) = {
    import signals.sparkSession.implicits._
    val g = InteractionGraph.graph(signals, formulary)
    (InteractionGraph.find(g).as[Key].collect().toSet, g.edges.count())
  }

  /** Writes the table, then runs both selections on the stored rows, so they start from the same counts. */
  def build(implicit spark: SparkSession): InteractionRun = {
    import spark.implicits._
    val settings = InteractionSettings.load(Settings.config)
    val caseDrug = Delta.read[CaseDrug](Tables.clean("case_drug"))
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
    val (_, joinSeconds) = timed {
      val signals = Interactions.build(
        caseDrug,
        Delta.read[CaseReaction](Tables.clean("case_reaction")),
        formulary,
        Delta.read[AdverseEventStat](EventCountsStage.StatsPath),
        Delta.read[DrugQuarterTotal](EventCountsStage.DrugTotalsPath),
        Delta.read[ReactionQuarterTotal](EventCountsStage.ReactionTotalsPath),
        Delta.read[QuarterTotal](EventCountsStage.QuarterTotalsPath),
        settings
      )
      Delta.overwrite(signals.coalesce(1), Path)
    }
    val stored = Delta.read[InteractionSignal](Path)
    val byJoin = joinKeys(stored)
    val graph =
      if (!settings.compareWithMotif) None
      else {
        val ((byGraph, edges), seconds) = timed(graphKeys(stored, formulary))
        if (byJoin != byGraph)
          throw new IllegalStateException(
            s"$Name: the two versions disagree: ${(byJoin -- byGraph).size} candidates only in the join " +
              s"version, ${(byGraph -- byJoin).size} only in the motif version"
          )
        Some(GraphRun(edges, byGraph.size.toLong, seconds))
      }
    InteractionRun(caseDrug.count(), stored.count(), joinSeconds, byJoin.size.toLong, graph)
  }

  /** `sbt "pipeline/runMain medsignal.advanced.interactions.InteractionStage"` prints what
    * `docs/results/V4.md` reports about the stored table.
    */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal advanced.interactions measurements")
    try {
      import spark.implicits._
      val names =
        Delta.read[FormularyDrug](Tables.raw("formulary")).collect().map(f => f.rxcui -> f.ingredient).toMap
      def named(rxcui: String): String = names.getOrElse(rxcui, rxcui)
      val stored = Delta.read[InteractionSignal](Path).persist()
      val rows = stored.collect().toSeq
      val byKey = rows.map(s => (s.rxcuiA, s.rxcuiB, s.term) -> s).toMap
      def shown(x: Option[Double]): String = x.map(v => f"$v%.2f").getOrElse("")
      val top = Interactions.topPairs(stored, 50)
      val lines = Seq(
        s"rows: ${rows.length}; pairs: ${rows.map(s => (s.rxcuiA, s.rxcuiB)).distinct.length}; " +
          s"terms: ${rows.map(_.term).distinct.length}",
        s"candidates: ${rows.count(Interactions.isCandidate)}; pairs with a candidate: " +
          s"${rows.filter(Interactions.isCandidate).map(s => (s.rxcuiA, s.rxcuiB)).distinct.length}",
        s"rows with a single-drug PRR not defined: ${rows.count(s => s.prrA.isEmpty || s.prrB.isEmpty)}",
        "",
        "| # | Drug A | Drug B | Best term | a | Pair cases | Pair PRR | PRR A | PRR B | Ratio |",
        "|---|---|---|---|---|---|---|---|---|---|"
      ) ++ top.zipWithIndex.map { case (t, i) =>
        val s = byKey((t.rxcuiA, t.rxcuiB, t.bestTerm))
        f"| ${i + 1} | ${named(t.rxcuiA)} | ${named(t.rxcuiB)} | ${t.bestTerm} | ${t.a} | ${t.pairCases} | " +
          f"${t.pairPrr}%.2f | ${shown(s.prrA)} | ${shown(s.prrB)} | ${t.interactionRatio}%.2f |"
      }
      val candidates = rows.filter(Interactions.isCandidate)
      val large = candidates
        .filter(_.a >= 50L)
        .sortBy(s => -s.interactionRatio.getOrElse(0.0))
        .take(15)
        .map(s =>
          f"| ${named(s.rxcuiA)} | ${named(s.rxcuiB)} | ${s.term} | ${s.a} | ${s.pairCases} | ${s.pairPrr}%.2f | " +
            f"${shown(s.prrA)} | ${shown(s.prrB)} | ${shown(s.interactionRatio)} |"
        )
      val more = Seq(
        "",
        "candidates by cases with both drugs and the reaction: " +
          Seq(3L, 5L, 10L, 20L, 50L, 100L).map(n => s"a >= $n: ${candidates.count(_.a >= n)}").mkString("; "),
        "",
        "candidates with a >= 50, highest ratio first",
        "| Drug A | Drug B | Term | a | Pair cases | Pair PRR | PRR A | PRR B | Ratio |",
        "|---|---|---|---|---|---|---|---|---|"
      ) ++ large
      println((lines ++ more).mkString("\n"))
    } finally spark.stop()
  }
}
