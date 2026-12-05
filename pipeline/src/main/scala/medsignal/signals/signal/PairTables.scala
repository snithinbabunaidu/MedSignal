package medsignal.signals.signal

import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{AdverseEventStat, DrugQuarterTotal, QuarterTotal, ReactionQuarterTotal}
import medsignal.stats.TwoByTwo
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.functions.{broadcast, coalesce, col, lit, sum}

/** The totals of one drug and reaction over all quarters: cases with both, serious cases among them, cases
  * with the drug, cases with the reaction.
  */
final case class PairMarginals(rxcui: String, term: String, nDr: Long, seriousCases: Long, nD: Long, nR: Long)

/** The 2x2 table of every formulary drug and reaction that occur together, from G1's four count tables.
  *
  * Three aggregations and one join: the pair totals, the drug totals (a lookup of about 150 rows), the
  * reaction totals (the one real join). There is no cross join, so a pair that never occurs has no row.
  */
object PairTables {

  /** All cases. */
  def total(totalQ: Dataset[QuarterTotal]): Long =
    totalQ.agg(coalesce(sum(col("cases")), lit(0L))).head().getLong(0)

  def marginals(
      stat: Dataset[AdverseEventStat],
      drugQ: Dataset[DrugQuarterTotal],
      reacQ: Dataset[ReactionQuarterTotal],
      formulary: Dataset[FormularyDrug]
  ): Dataset[PairMarginals] = {
    import stat.sparkSession.implicits._
    val pair = stat
      .groupBy(col("rxcui"), col("term"))
      .agg(sum(col("cases")).as("nDr"), sum(col("seriousCases")).as("seriousCases"))
    val drug = drugQ
      .groupBy(col("rxcui"))
      .agg(sum(col("cases")).as("nD"))
      .join(broadcast(formulary.select(col("rxcui")).distinct()), "rxcui")
    val reaction = reacQ.groupBy(col("term")).agg(sum(col("cases")).as("nR"))
    pair.join(broadcast(drug), "rxcui").join(reaction, "term").as[PairMarginals]
  }

  /** The table of one pair; nothing when a cell would be negative. */
  def tableOf(n: Long, m: PairMarginals): Option[PairTable] =
    TwoByTwo
      .fromMarginals(n, m.nD, m.nR, m.nDr)
      .map(t => PairTable(m.rxcui, m.term, t.a, t.b, t.c, t.d, m.seriousCases))

  /** Fails when any pair has totals that cannot form a table: the count tables are then inconsistent, and the
    * first such pair is named.
    */
  def build(
      stat: Dataset[AdverseEventStat],
      drugQ: Dataset[DrugQuarterTotal],
      reacQ: Dataset[ReactionQuarterTotal],
      totalQ: Dataset[QuarterTotal],
      formulary: Dataset[FormularyDrug]
  ): Dataset[PairTable] = {
    import stat.sparkSession.implicits._
    val n = total(totalQ)
    val rows = marginals(stat, drugQ, reacQ, formulary)
    rows.filter(m => tableOf(n, m).isEmpty).head(1).headOption.foreach { m =>
      throw new IllegalStateException(
        s"${SignalStage.Name}: the counts are inconsistent for ${m.rxcui} and ${m.term}: " +
          s"$n cases in all, ${m.nD} with the drug, ${m.nR} with the reaction, ${m.nDr} with both"
      )
    }
    rows.flatMap(m => tableOf(n, m))
  }
}
