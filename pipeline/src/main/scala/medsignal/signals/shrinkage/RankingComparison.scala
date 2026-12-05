package medsignal.signals.shrinkage

/** One place in a ranking of drug and reaction pairs.
  *
  * @param a
  *   cases with both the drug and the reaction
  * @param value
  *   what the ranking is ordered by
  * @param rank
  *   1 for the first
  */
final case class Ranked(rxcui: String, term: String, a: Long, value: Double, rank: Int) {
  def pair: (String, String) = (rxcui, term)
}

/** Measures for comparing two ranked lists. Pure. */
object RankingComparison {

  private def pairs(x: Seq[Ranked]): Set[(String, String)] = x.map(_.pair).toSet

  /** The pairs that are in both lists. */
  def overlap(x: Seq[Ranked], y: Seq[Ranked]): Int = pairs(x).intersect(pairs(y)).size

  /** Overlap over the size of the union; 0 for two empty lists. */
  def jaccard(x: Seq[Ranked], y: Seq[Ranked]): Double = {
    val union = pairs(x).union(pairs(y)).size
    if (union == 0) 0.0 else overlap(x, y).toDouble / union.toDouble
  }

  /** Spearman's rank correlation over the pairs in both lists: they are ranked again from 1 to n within each
    * list, then `1 - 6 * sum(d^2) / (n * (n^2 - 1))`. Nothing below three common pairs.
    */
  def spearman(x: Seq[Ranked], y: Seq[Ranked]): Option[Double] = {
    val common = pairs(x).intersect(pairs(y))
    val n = common.size
    if (n < 3) None
    else {
      def within(list: Seq[Ranked]): Map[(String, String), Int] =
        list.filter(r => common(r.pair)).sortBy(_.rank).map(_.pair).zipWithIndex.toMap
      val inX = within(x)
      val inY = within(y)
      val squared = common.toSeq.map { p =>
        val d = (inX(p) - inY(p)).toDouble
        d * d
      }.sum
      Some(1.0 - 6.0 * squared / (n.toDouble * (n.toDouble * n.toDouble - 1.0)))
    }
  }

  /** The median of `a`; the mean of the middle two for an even count; 0 for an empty list. */
  def medianCases(x: Seq[Ranked]): Double = {
    val sorted = x.map(_.a).sorted
    val n = sorted.length
    if (n == 0) 0.0
    else if (n % 2 == 1) sorted(n / 2).toDouble
    else (sorted(n / 2 - 1) + sorted(n / 2)).toDouble / 2.0
  }

  /** The share of the list with fewer than `below` cases; 0 for an empty list. */
  def smallCountShare(x: Seq[Ranked], below: Long = 5L): Double =
    if (x.isEmpty) 0.0 else x.count(_.a < below).toDouble / x.length.toDouble

  /** How many pairs of the list are known warnings. */
  def warningsHit(x: Seq[Ranked], warnings: Set[(String, String)]): Int = x.count(r => warnings(r.pair))

  /** The pairs of `x` that are not in `y`, in the order of `x`. */
  def onlyIn(x: Seq[Ranked], y: Seq[Ranked]): Seq[Ranked] = {
    val other = pairs(y)
    x.filterNot(r => other(r.pair))
  }
}
