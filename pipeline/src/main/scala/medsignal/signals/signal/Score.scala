package medsignal.signals.signal

import medsignal.stats.{Disproportionality, TwoByTwo}

/** How much the two factors add to the score. A weight of 0 leaves the factor out; a weight of 1 adds it in
  * full. `growthCap` is the most that growth can add to the growth factor.
  */
final case class ScoreWeights(serious: Double, growth: Double, growthCap: Double)

/** The ranking score and its components. Pure.
  *
  * `score = ic025 + serious * log2(1 + seriousShare) + growth * log2(1 + min(max(growth4q, 0), growthCap))`
  *
  * The base is IC025, the lower end of the 95% interval of the information component: log2 of observed over
  * expected cases, with half a case added to both, so that a pair is pulled towards zero when its counts are
  * small or when the reaction is hardly ever reported without the drug. G4 compared it with the lower bound
  * of the odds ratio and chose it (`docs/results/G4.md`).
  *
  * IC025 is on a log2 scale, so a factor is added as a logarithm, which is the same as multiplying the
  * observed-to-expected ratio by it. At full weight each adds between 0 and 1: a signal made only of serious
  * cases ranks one doubling higher than one with none, and so does one whose cases doubled. Falling counts do
  * not lower the score, and the sum has the right direction for a negative base too. The weights default to 0
  * (`conf.d/G3.conf`): the ranking that G4 tested is IC025 alone.
  */
object Score {

  private val Ln2 = math.log(2.0)

  private def log2(x: Double): Double = math.log(x) / Ln2

  /** The share of the `a` cases that are serious; 0 when there are no cases. */
  def seriousShare(seriousCases: Long, a: Long): Double =
    if (a == 0L) 0.0 else seriousCases.toDouble / a.toDouble

  /** `1 + min(max(growth4q, 0), growthCap)`. */
  def growthFactor(growth4q: Double, growthCap: Double): Double =
    1.0 + math.min(math.max(growth4q, 0.0), growthCap)

  def score(ic025: Double, seriousShare: Double, growth4q: Double, weights: ScoreWeights): Double =
    ic025 + weights.serious * log2(1.0 + seriousShare) +
      weights.growth * log2(growthFactor(growth4q, weights.growthCap))

  /** The score of a stored signal, from its cells and its stored components. */
  def of(
      a: Long,
      b: Long,
      c: Long,
      d: Long,
      seriousShare: Double,
      growth4q: Double,
      weights: ScoreWeights
  ): Double =
    score(Disproportionality.ic025(TwoByTwo(a, b, c, d)), seriousShare, growth4q, weights)
}
