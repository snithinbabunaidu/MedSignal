package medsignal.labeltext.eval

/** One reaction on one section of one label version, with its negation flag. */
final case class Item(setId: String, version: Int, loinc: String, term: String, negated: Boolean) {
  def key: (String, Int, String, String) = (setId, version, loinc, term)
}

/** The comparison of the extractor with the checked set.
  *
  * @param overNegated
  *   true positives the checked set has as plain and the extractor as negated
  */
final case class Counts(
    truePositives: Long,
    falsePositives: Long,
    falseNegatives: Long,
    precision: Double,
    recall: Double,
    negatedChecked: Long,
    negatedCorrect: Long,
    negationAccuracy: Double,
    overNegated: Long
)

/** Set comparison of checked and extracted items. Pure. */
object Scorer {

  def score(checked: Set[Item], extracted: Set[Item]): Counts = {
    val c = checked.map(i => i.key -> i.negated).toMap
    val e = extracted.map(i => i.key -> i.negated).toMap
    val both = c.keySet.intersect(e.keySet)
    val tp = both.size.toLong
    val fp = (e.keySet -- c.keySet).size.toLong
    val fn = (c.keySet -- e.keySet).size.toLong
    val negatedChecked = both.count(c).toLong
    val negatedCorrect = both.count(k => c(k) && e(k)).toLong
    Counts(
      tp,
      fp,
      fn,
      ratio(tp, tp + fp),
      ratio(tp, tp + fn),
      negatedChecked,
      negatedCorrect,
      ratio(negatedCorrect, negatedChecked),
      both.count(k => !c(k) && e(k)).toLong
    )
  }

  /** The false positives (extracted only) and the false negatives (checked only), compared on the key. */
  def misses(checked: Set[Item], extracted: Set[Item]): (Set[Item], Set[Item]) = {
    val c = checked.map(_.key)
    val e = extracted.map(_.key)
    (extracted.filterNot(i => c(i.key)), checked.filterNot(i => e(i.key)))
  }

  /** 0.0 when the denominator is zero. */
  def ratio(n: Long, d: Long): Double = if (d == 0L) 0.0 else n.toDouble / d.toDouble

  /** Items only the extractor found, or only the checked set has, counted by term, most frequent first. */
  def topTerms(items: Set[Item], n: Int): Seq[(String, Int)] =
    items.toSeq.groupBy(_.term).view.mapValues(_.size).toSeq.sortBy { case (t, k) => (-k, t) }.take(n)
}
