package medsignal.advanced.ranking

import scala.util.Random

import org.apache.spark.ml.evaluation.BinaryClassificationEvaluator
import org.apache.spark.sql.DataFrame

/** The bootstrap interval of a PR-AUC.
  *
  * @param resamples
  *   resamples that held at least one positive; the others have no PR-AUC and are left out
  */
final case class BootstrapInterval(lower: Double, upper: Double, resamples: Int)

/** Area under the precision-recall curve of a ranking, as average precision: the mean, over the positives, of
  * the precision at the rank of each. Pairs are (prediction, label); a higher prediction ranks first.
  */
object PrAuc {

  private def isPositive(label: Double): Boolean = label > 0.5

  /** Average precision of pairs that are already in descending order of prediction. Examples with the same
    * prediction share one rank, the last of their group, so the order inside a tie does not matter. `None`
    * when there is no positive.
    */
  def ofSorted(sorted: Iterable[(Double, Double)]): Option[Double] = {
    val walked = sorted
      .foldLeft(Walk(0, 0, 0.0, 0.0, 0, 0)) { case (walk, (prediction, label)) =>
        val hit = if (isPositive(label)) 1 else 0
        if (walk.size > 0 && walk.value == prediction) walk.copy(hits = walk.hits + hit, size = walk.size + 1)
        else walk.closed.copy(value = prediction, hits = hit, size = 1)
      }
      .closed
    if (walked.found == 0) None else Some(walked.total / walked.found.toDouble)
  }

  /** The state of one pass down a ranking: the examples and positives of the groups already closed, the sum
    * of precision over their positives, and the group of equal predictions that is still open.
    */
  private final case class Walk(found: Int, seen: Int, total: Double, value: Double, hits: Int, size: Int) {

    /** Adds the open group: each of its positives counts with the precision at the end of the group. */
    def closed: Walk =
      if (size == 0) this
      else {
        val foundNow = found + hits
        val seenNow = seen + size
        Walk(foundNow, seenNow, total + hits.toDouble * foundNow.toDouble / seenNow.toDouble, value, 0, 0)
      }
  }

  /** Average precision of (prediction, label) pairs in any order. */
  def averagePrecision(pairs: Seq[(Double, Double)]): Option[Double] = ofSorted(pairs.sortBy(p => -p._1))

  /** The value at share `p` of an ascending sequence, by the nearest rank. */
  def percentile(ascending: IndexedSeq[Double], p: Double): Option[Double] =
    if (ascending.isEmpty) None
    else {
      val rank = math.ceil(p * ascending.length.toDouble).toInt
      Some(ascending(math.min(math.max(rank, 1), ascending.length) - 1))
    }

  /** The 2.5th and 97.5th percentiles of the average precision over `bootstrap` resamples of the pairs, drawn
    * with replacement from a generator with the given seed. `None` when no resample holds a positive.
    */
  def interval(pairs: Seq[(Double, Double)], bootstrap: Int, seed: Long): Option[BootstrapInterval] = {
    val sorted = pairs.sortBy(p => -p._1).toVector
    val random = new Random(seed)
    val values = Vector
      .fill(bootstrap) {
        // the picks are sorted, so the resample is in descending order of prediction like `sorted`
        ofSorted(Array.fill(sorted.length)(random.nextInt(sorted.length)).sorted.view.map(sorted))
      }
      .flatten
      .sorted
    for {
      lower <- percentile(values, 0.025)
      upper <- percentile(values, 0.975)
    } yield BootstrapInterval(lower, upper, values.length)
  }

  /** The same area as Spark MLlib computes it, from the columns `prediction` and `label`. MLlib joins the
    * points of the curve with straight lines, so its value differs a little from the average precision.
    */
  def mllib(scored: DataFrame): Double =
    new BinaryClassificationEvaluator()
      .setLabelCol("label")
      .setRawPredictionCol("prediction")
      .setMetricName("areaUnderPR")
      .evaluate(scored)
}
