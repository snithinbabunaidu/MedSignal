package medsignal.advanced.interactions

import com.typesafe.config.Config

/** The thresholds of `conf.d/V4.conf`.
  *
  * @param minPairCases
  *   a pair is kept when at least this many cases have both drugs
  * @param minPairReactionCases
  *   a pair and reaction are kept when at least this many cases have both drugs and the reaction
  * @param compareWithMotif
  *   find the candidates a second time with the graph search and fail when the two disagree
  */
final case class InteractionSettings(
    minPairCases: Long,
    minPairReactionCases: Long,
    compareWithMotif: Boolean
)

object InteractionSettings {

  def load(config: Config): InteractionSettings =
    InteractionSettings(
      config.getLong("medsignal.interactions.minPairCases"),
      config.getLong("medsignal.interactions.minPairReactionCases"),
      config.getBoolean("medsignal.interactions.compareWithMotif")
    )

  /** `medsignal.evaluation.enabled`, shared by the evaluation tasks; off when the key is absent. */
  def evaluationEnabled(config: Config): Boolean = {
    val key = "medsignal.evaluation.enabled"
    config.hasPath(key) && config.getBoolean(key)
  }
}
