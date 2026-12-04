package medsignal.signals.signal

/** The ranking score and its components. Pure.
  *
  * `score = rorLower * (1 + seriousShare) * (1 + min(max(growth4q, 0), growthCap))`
  *
  * The base is the lower end of the 95% interval of the reporting odds ratio, which moves towards 1 when the
  * counts are small. Each of the two factors is between 1 and 2 (with the default cap of 1), so the base
  * statistic leads: a signal made only of serious cases ranks twice as high as one with none, and so does one
  * whose cases doubled. Falling counts do not lower the score.
  */
object Score {

  /** The share of the `a` cases that are serious; 0 when there are no cases. */
  def seriousShare(seriousCases: Long, a: Long): Double =
    if (a == 0L) 0.0 else seriousCases.toDouble / a.toDouble

  /** `1 + min(max(growth4q, 0), growthCap)`. */
  def growthFactor(growth4q: Double, growthCap: Double): Double =
    1.0 + math.min(math.max(growth4q, 0.0), growthCap)

  def score(rorLower: Double, seriousShare: Double, growth4q: Double, growthCap: Double): Double =
    rorLower * (1.0 + seriousShare) * growthFactor(growth4q, growthCap)
}
