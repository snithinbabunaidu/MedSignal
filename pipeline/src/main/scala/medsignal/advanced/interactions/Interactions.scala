package medsignal.advanced.interactions

import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{AdverseEventStat, DrugQuarterTotal, QuarterTotal, ReactionQuarterTotal}
import medsignal.stats.{Disproportionality, TwoByTwo}
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.functions.{broadcast, coalesce, col, lit, sum}

/** The statistics of drug pairs, and the selections the tasks after this one use. */
object Interactions {

  /** The pair PRR over the higher single-drug PRR. `None` when neither single-drug PRR is defined. */
  def ratio(pairPrr: Double, prrA: Option[Double], prrB: Option[Double]): Option[Double] =
    (prrA.toSeq ++ prrB.toSeq).filter(_ > 0.0).maxOption.map(pairPrr / _)

  /** The PRR of one drug with the reaction over all of the drug's cases. `None` when it is not defined. */
  def singlePrr(total: Long, drugCases: Long, termCases: Long, withTerm: Long): Option[Double] =
    TwoByTwo.fromMarginals(total, drugCases, termCases, withTerm).flatMap(Disproportionality.prr)

  /** The row for one pair and reaction, or `None` when its PRR or chi-square is not defined. */
  def signal(k: PairReactionCounts): Option[InteractionSignal] =
    for {
      table <- TwoByTwo.fromMarginals(k.total, k.pairCases, k.termCases, k.a)
      pairPrr <- Disproportionality.prr(table)
      chiSquare <- Disproportionality.chiSquare(table)
    } yield {
      val prrA = singlePrr(k.total, k.casesA, k.termCases, k.casesAWithTerm)
      val prrB = singlePrr(k.total, k.casesB, k.termCases, k.casesBWithTerm)
      InteractionSignal(
        k.rxcuiA,
        k.rxcuiB,
        k.term,
        k.pairCases,
        table.a,
        table.b,
        table.c,
        table.d,
        pairPrr,
        chiSquare,
        prrA,
        prrB,
        ratio(pairPrr, prrA, prrB)
      )
    }

  /** Puts the background counts next to each pair and reaction with at least `minPairReactionCases` cases.
    * The background comes from the count tables summed over quarters: a case is in exactly one quarter, so
    * the sums count distinct cases.
    */
  def counts(
      pairReaction: DataFrame,
      stats: Dataset[AdverseEventStat],
      drugTotals: Dataset[DrugQuarterTotal],
      reactionTotals: Dataset[ReactionQuarterTotal],
      quarterTotals: Dataset[QuarterTotal],
      minPairReactionCases: Long
  ): Dataset[PairReactionCounts] = {
    import pairReaction.sparkSession.implicits._
    val total = quarterTotals.agg(coalesce(sum(col("cases")), lit(0L))).as[Long].head()
    val perTerm = reactionTotals.groupBy(col("term")).agg(sum(col("cases")).as("termCases"))
    val perDrug = drugTotals.groupBy(col("rxcui")).agg(sum(col("cases")).as("n"))
    val drugTerm = stats.groupBy(col("rxcui"), col("term")).agg(sum(col("cases")).as("n"))
    def drug(side: String): DataFrame =
      broadcast(perDrug.select(col("rxcui").as(s"rxcui$side"), col("n").as(s"cases$side")))
    def withTerm(side: String): DataFrame =
      drugTerm.select(col("rxcui").as(s"rxcui$side"), col("term"), col("n").as(s"cases${side}WithTerm"))
    pairReaction
      .filter(col("a") >= minPairReactionCases)
      .join(broadcast(perTerm), Seq("term"))
      .join(drug("A"), Seq("rxcuiA"))
      .join(drug("B"), Seq("rxcuiB"))
      .join(withTerm("A"), Seq("rxcuiA", "term"))
      .join(withTerm("B"), Seq("rxcuiB", "term"))
      .withColumn("total", lit(total))
      .as[PairReactionCounts]
  }

  /** `results.InteractionSignal` from the clean tables and the count tables. */
  def build(
      caseDrug: Dataset[CaseDrug],
      caseReaction: Dataset[CaseReaction],
      formulary: Dataset[FormularyDrug],
      stats: Dataset[AdverseEventStat],
      drugTotals: Dataset[DrugQuarterTotal],
      reactionTotals: Dataset[ReactionQuarterTotal],
      quarterTotals: Dataset[QuarterTotal],
      settings: InteractionSettings
  ): Dataset[InteractionSignal] = {
    import caseDrug.sparkSession.implicits._
    val pairReaction =
      PairCounts.pairReaction(PairCounts.pairs(caseDrug, formulary), caseReaction, settings.minPairCases)
    counts(pairReaction, stats, drugTotals, reactionTotals, quarterTotals, settings.minPairReactionCases)
      .flatMap(k => signal(k))
  }

  /** A pair and reaction that pass the screen while neither drug alone does. */
  def isCandidate(s: InteractionSignal): Boolean =
    s.pairPrr >= Disproportionality.MinPrr && s.chiSquare >= Disproportionality.MinChiSquare &&
      s.prrA.forall(_ < Disproportionality.MinPrr) && s.prrB.forall(_ < Disproportionality.MinPrr) &&
      s.interactionRatio.isDefined

  def candidates(signals: Dataset[InteractionSignal]): Dataset[InteractionSignal] =
    signals.filter(s => isCandidate(s))

  /** Higher ratio first, then more cases, then the term in alphabetical order. */
  private def better(x: InteractionSignal, y: InteractionSignal): Boolean = {
    val (rx, ry) = (x.interactionRatio.getOrElse(0.0), y.interactionRatio.getOrElse(0.0))
    if (rx != ry) rx > ry else if (x.a != y.a) x.a > y.a else x.term <= y.term
  }

  /** For each pair its candidate row with the highest ratio; the `n` pairs with the highest ratios, ties by
    * more cases and then by the drugs.
    */
  def topPairs(signals: Dataset[InteractionSignal], n: Int): Seq[TopPair] = {
    import signals.sparkSession.implicits._
    candidates(signals)
      .groupByKey(s => (s.rxcuiA, s.rxcuiB))
      .reduceGroups((x, y) => if (better(x, y)) x else y)
      .map(_._2)
      .collect()
      .toSeq
      .sortBy(s => (-s.interactionRatio.getOrElse(0.0), -s.a, s.rxcuiA, s.rxcuiB))
      .take(n)
      .map(s =>
        TopPair(s.rxcuiA, s.rxcuiB, s.term, s.interactionRatio.getOrElse(0.0), s.pairPrr, s.a, s.pairCases)
      )
  }
}
