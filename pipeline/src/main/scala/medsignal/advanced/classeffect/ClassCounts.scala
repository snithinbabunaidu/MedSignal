package medsignal.advanced.classeffect

import medsignal.backtest.asof.Quarters
import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.clean.cases.Case
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{QuarterTotal, ReactionQuarterTotal}
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.functions.{broadcast, col}

/** New cases of one class and term in one quarter. */
final case class ClassTermQuarter(drugClass: String, term: String, quarter: String, cases: Long)

/** Pooled counts of a drug class, as of the end of every quarter.
  *
  * A case sits in exactly one quarter, the quarter it was first received, so counts per quarter add up and
  * the count as of a quarter is a running total.
  */
object ClassCounts {

  /** The quarters that get a row: every quarter from the first to the last of `quarters`, gaps filled, and
    * not before `from` when it is given. Ascending.
    */
  def grid(quarters: Seq[String], from: Option[String]): Seq[String] =
    (for {
      first <- quarters.sorted.headOption
      last <- quarters.sorted.lastOption
    } yield Quarters.range(first, last).filter(q => from.forall(q >= _))).getOrElse(Seq.empty)

  /** The running total at each quarter of `grid` (ascending): everything counted in that quarter or before
    * it, also before the first quarter of the grid. A quarter with no new cases keeps the total of the
    * quarter before. Quarters at which nothing has been counted yet give no entry.
    */
  def running(grid: Seq[String], perQuarter: Seq[(String, Long)]): Seq[(String, Long)] =
    grid
      .foldLeft((perQuarter.sortBy(_._1), 0L, Vector.empty[(String, Long)])) { case ((rest, total, out), q) =>
        val (due, later) = rest.span(_._1 <= q)
        val now = total + due.map(_._2).sum
        (later, now, if (now > 0L) out :+ (q -> now) else out)
      }
      ._3

  /** `caseid`, `drugClass` and `quarter`: one row per case and class, however many drugs of the class the
    * case lists.
    */
  def classCases(
      cases: Dataset[Case],
      caseDrug: Dataset[CaseDrug],
      formulary: Dataset[FormularyDrug]
  ): DataFrame =
    caseDrug
      .join(broadcast(formulary.select(col("rxcui"), col("drugClass")).distinct()), Seq("rxcui"))
      .select(col("caseid"), col("drugClass"))
      .distinct()
      .join(cases.select(col("caseid"), col("quarter")), Seq("caseid"))

  /** One row per class, term and quarter from the first quarter in which the class and the term share a case.
    * The class counts come from the clean tables; the term and all-case totals are G1's background totals.
    * There is no cross join of classes and terms: only pairs that occur are built.
    *
    * @param fromQuarter
    *   no rows before this quarter; earlier cases are still counted in the running totals
    */
  def byQuarter(
      cases: Dataset[Case],
      caseDrug: Dataset[CaseDrug],
      caseReaction: Dataset[CaseReaction],
      formulary: Dataset[FormularyDrug],
      reactionTotals: Dataset[ReactionQuarterTotal],
      quarterTotals: Dataset[QuarterTotal],
      fromQuarter: Option[String] = None
  ): Dataset[ClassQuarterCount] = {
    import cases.sparkSession.implicits._
    val allNew = quarterTotals.map(t => (t.quarter, t.cases)).collect().toSeq
    val quarters = grid(allNew.map(_._1), fromQuarter).toVector
    val allCases = running(quarters, allNew).toMap

    val ofClass = classCases(cases, caseDrug, formulary)
    val classTotals = ofClass
      .groupBy(col("drugClass"), col("quarter"))
      .count()
      .as[(String, String, Long)]
      .collect()
      .toSeq
      .groupBy(_._1)
      .flatMap { case (drugClass, rows) =>
        running(quarters, rows.map(r => (r._2, r._3))).map { case (q, n) => (drugClass, q) -> n }
      }

    val pairTotals = ofClass
      .join(caseReaction, Seq("caseid"))
      .groupBy(col("drugClass"), col("term"), col("quarter"))
      .count()
      .select(col("drugClass"), col("term"), col("quarter"), col("count").as("cases"))
      .as[ClassTermQuarter]
      .groupByKey(p => (p.drugClass, p.term))
      .flatMapGroups { (pair: (String, String), rows: Iterator[ClassTermQuarter]) =>
        running(quarters, rows.map(r => (r.quarter, r.cases)).toSeq).map { case (q, n) =>
          (pair._1, pair._2, q, n)
        }
      }
      .toDF("drugClass", "term", "quarter", "classTermCases")

    val termTotals = reactionTotals
      .groupByKey(_.term)
      .flatMapGroups { (term: String, rows: Iterator[ReactionQuarterTotal]) =>
        running(quarters, rows.map(r => (r.quarter, r.cases)).toSeq).map { case (q, n) => (term, q, n) }
      }
      .toDF("term", "quarter", "termCases")

    pairTotals
      .join(termTotals, Seq("term", "quarter"))
      .select(col("drugClass"), col("term"), col("quarter"), col("classTermCases"), col("termCases"))
      .as[(String, String, String, Long, Long)]
      .map { case (drugClass, term, q, both, termCases) =>
        ClassQuarterCount(
          drugClass,
          term,
          q,
          both,
          classTotals.getOrElse((drugClass, q), 0L),
          termCases,
          allCases.getOrElse(q, 0L)
        )
      }
  }
}
