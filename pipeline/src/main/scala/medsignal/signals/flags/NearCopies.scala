package medsignal.signals.flags

/** Finds reports that are near copies of each other by their reaction lists. Pure.
  *
  * The same patient reported by the makers of several of their drugs arrives as separate cases with almost
  * the same list of reactions. Two long lists that agree this closely by chance are very unlikely; two short
  * ones are not, so only long lists are compared.
  */
object NearCopies {

  /** Shared terms over all terms of the two lists. 0 when both are empty. */
  def similarity(a: Set[String], b: Set[String]): Double = {
    val shared = a.count(b.contains)
    val all = a.size + b.size - shared
    if (all == 0) 0.0 else shared.toDouble / all.toDouble
  }

  /** The size of the largest group of lists that are each at least `threshold` similar to the group's first
    * member. Lists are taken longest first, ties by their terms, so the answer does not depend on the order
    * given.
    */
  def largestGroup(lists: Seq[Set[String]], threshold: Double): Int = {
    val ordered = lists.sortBy(l => (-l.size, l.toSeq.sorted.mkString("|")))
    val groups = ordered.foldLeft(Vector.empty[(Set[String], Int)]) { (groups, list) =>
      groups.indexWhere { case (first, _) => similarity(first, list) >= threshold } match {
        case -1 => groups :+ (list -> 1)
        case i  => groups.updated(i, groups(i)._1 -> (groups(i)._2 + 1))
      }
    }
    groups.map(_._2).maxOption.getOrElse(0)
  }
}
