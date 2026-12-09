package medsignal.signals.signal

import com.typesafe.config.Config
import medsignal.stats.{Disproportionality, TwoByTwo}

/** The thresholds of the screen and the constants of the score and flags. Defaults are in `conf.d/G3.conf`.
  *
  * @param minCases
  *   the fewest cases with both the drug and the reaction
  * @param growthCap
  *   the most that growth can add to the score's growth factor
  * @param seriousWeight
  *   how much of the serious-share factor is added to the score, from 0 (none) to 1 (all)
  * @param growthWeight
  *   how much of the growth factor is added to the score, from 0 to 1
  * @param spikeMinCases
  *   the fewest cases in a quarter for it to count as a spike
  * @param spikeRatio
  *   how many times the previous quarter a spike must reach
  * @param indicationMinCases
  *   the fewest cases in which the reaction is given as the reason for the drug
  */
final case class SignalSettings(
    minPrr: Double,
    minChiSquare: Double,
    minCases: Long,
    growthCap: Double,
    seriousWeight: Double,
    growthWeight: Double,
    spikeMinCases: Long,
    spikeRatio: Double,
    indicationMinCases: Long
) {

  /** The weights of the score. */
  def weights: ScoreWeights = ScoreWeights(seriousWeight, growthWeight, growthCap)

  /** The screen: enough cases, and PRR and chi-square both defined and at least their thresholds. */
  def passes(t: TwoByTwo): Boolean =
    t.a >= minCases &&
      Disproportionality.prr(t).exists(_ >= minPrr) &&
      Disproportionality.chiSquare(t).exists(_ >= minChiSquare)
}

object SignalSettings {

  private val Root = "medsignal.signals"

  /** Reads `medsignal.signals.*`. A missing key fails with its name. */
  def load(config: Config): SignalSettings = {
    val c = config.getConfig(Root)
    SignalSettings(
      minPrr = c.getDouble("screen.minPrr"),
      minChiSquare = c.getDouble("screen.minChiSquare"),
      minCases = c.getLong("screen.minCases"),
      growthCap = c.getDouble("score.growthCap"),
      seriousWeight = c.getDouble("score.seriousWeight"),
      growthWeight = c.getDouble("score.growthWeight"),
      spikeMinCases = c.getLong("spike.minCases"),
      spikeRatio = c.getDouble("spike.ratio"),
      indicationMinCases = c.getLong("indication.minCases")
    )
  }
}
