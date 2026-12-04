package medsignal.signals.signal

import medsignal.stats.TwoByTwo

/** Pure functions over the cases of a pair per quarter. `quarters` is always the sorted list of every quarter
  * that is counted; a quarter missing from a series has 0 cases.
  */
object Trend {

  private def in(cases: Map[String, Long])(quarter: String): Long = cases.getOrElse(quarter, 0L)

  /** `(recent - prior) / max(prior, 1)`: `recent` is the sum over the last four quarters, `prior` the sum
    * over the four before them. With fewer than eight quarters `prior` uses what exists; with fewer than five
    * the result is 0.
    */
  def growth4q(quarters: Seq[String], cases: Map[String, Long]): Double =
    if (quarters.length < 5) 0.0
    else {
      val recent = quarters.takeRight(4).map(in(cases)).sum
      val prior = quarters.dropRight(4).takeRight(4).map(in(cases)).sum
      (recent - prior).toDouble / math.max(prior, 1L).toDouble
    }

  /** True when one of the last four quarters has at least `minCases` cases and at least `ratio` times the
    * quarter before it (counted as 1 when it had none).
    */
  def spike(quarters: Seq[String], cases: Map[String, Long], minCases: Long, ratio: Double): Boolean = {
    val counts = quarters.map(in(cases))
    val previous = 0L +: counts.dropRight(1)
    counts.zip(previous).takeRight(4).exists { case (now, before) =>
      now >= minCases && now.toDouble >= ratio * math.max(before, 1L).toDouble
    }
  }

  /** The first quarter at which the 2x2 table built from the counts up to and including it passes the screen.
    * It uses today's deduplicated data bucketed by quarter, so it is an approximation of what was known at
    * the time.
    */
  def firstFlagged(
      quarters: Seq[String],
      pair: Map[String, Long],
      drug: Map[String, Long],
      reaction: Map[String, Long],
      total: Map[String, Long],
      passes: TwoByTwo => Boolean
  ): Option[String] = {
    val upTo = quarters
      .scanLeft((0L, 0L, 0L, 0L)) { case ((n, d, r, both), quarter) =>
        (n + in(total)(quarter), d + in(drug)(quarter), r + in(reaction)(quarter), both + in(pair)(quarter))
      }
      .tail
    quarters.zip(upTo).collectFirst {
      case (quarter, (n, d, r, both)) if TwoByTwo.fromMarginals(n, d, r, both).exists(passes) => quarter
    }
  }

  /** Moves the cases of every quarter before `first` into `first`. The quarters before the first loaded FAERS
    * file hold only the cases that were followed up later, so they are counted as "known by `first`" and not
    * as quarters of their own.
    */
  def foldEarlier(first: String, cases: Map[String, Long]): Map[String, Long] = {
    val (earlier, kept) = cases.partition { case (quarter, _) => quarter < first }
    if (earlier.isEmpty) kept else kept.updated(first, kept.getOrElse(first, 0L) + earlier.values.sum)
  }
}
