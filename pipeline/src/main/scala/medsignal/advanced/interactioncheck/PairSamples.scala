package medsignal.advanced.interactioncheck

import medsignal.advanced.interactions.{InteractionSignal, Interactions}
import org.apache.spark.sql.Dataset

/** The three samples of drug pairs. Every pair is ordered `rxcuiA < rxcuiB`; the random samples are distinct,
  * never in the top list, and reproducible from the seed. When fewer pairs exist than asked for, all of them
  * are taken.
  */
object PairSamples {

  type Pair = (String, String)

  def ordered(x: String, y: String): Pair = if (x < y) (x, y) else (y, x)

  /** The `n` pairs of `Interactions.topPairs`. */
  def top(signals: Dataset[InteractionSignal], n: Int): Seq[Pair] =
    Interactions.topPairs(signals, n).map(p => ordered(p.rxcuiA, p.rxcuiB))

  /** `n` pairs drawn from every pair of two different formulary drugs. */
  def randomFormulary(rxcuis: Seq[String], n: Int, seed: Long, exclude: Set[Pair]): Seq[Pair] = {
    val drugs = rxcuis.distinct.sorted
    val all = for {
      (x, i) <- drugs.zipWithIndex
      y <- drugs.drop(i + 1)
    } yield (x, y)
    draw(all, n, seed, exclude)
  }

  /** `n` pairs drawn from the pairs with at least one row in `results.InteractionSignal`, that is pairs
    * reported together in FAERS.
    */
  def randomCoReported(
      signals: Dataset[InteractionSignal],
      n: Int,
      seed: Long,
      exclude: Set[Pair]
  ): Seq[Pair] = {
    import signals.sparkSession.implicits._
    val all = signals.map(s => ordered(s.rxcuiA, s.rxcuiB)).distinct().collect().toSeq
    draw(all, n, seed, exclude)
  }

  /** Sorts first, so the draw does not depend on the order the pairs arrived in. */
  def draw(pairs: Seq[Pair], n: Int, seed: Long, exclude: Set[Pair]): Seq[Pair] = {
    val pool = pairs.map { case (x, y) => ordered(x, y) }.distinct.filterNot(exclude).sorted
    new scala.util.Random(seed).shuffle(pool).take(n).sorted
  }
}
