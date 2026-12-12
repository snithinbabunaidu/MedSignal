package medsignal.advanced.ranking

import com.typesafe.config.Config
import medsignal.backtest.asof.SignalHistory

/** One signal at the first quarter it was flagged, as a ranking model sees it. Every feature is read from the
  * history row of that quarter, so nothing later than `quarter` is in it.
  *
  * @param quarter
  *   the first quarter in which the pair was a flagged candidate
  * @param logCases
  *   `log(1 + a)`
  * @param prr
  *   `log(1 + PRR)`: the raw ratio runs into the thousands
  * @param chiSquare
  *   `log(1 + chi-square)`
  * @param indicationFlag
  *   1.0 or 0.0
  * @param spikeFlag
  *   1.0 or 0.0
  * @param classPeers
  *   other drugs of the same formulary class that were flagged for the term in that quarter
  * @param score
  *   the transparent score in that quarter: the baseline, never a model feature
  * @param label
  *   1.0 when the pair was labeled or warned about within the horizon, else 0.0
  */
final case class RankingExample(
    rxcui: String,
    term: String,
    quarter: String,
    logCases: Double,
    prr: Double,
    chiSquare: Double,
    rorLower: Double,
    seriousShare: Double,
    growth4q: Double,
    indicationFlag: Double,
    spikeFlag: Double,
    classPeers: Double,
    score: Double,
    label: Double
)

/** The columns of a history row that an example is built from. */
final case class Candidate(
    rxcui: String,
    term: String,
    quarter: String,
    a: Long,
    prr: Double,
    chiSquare: Double,
    rorLower: Double,
    seriousShare: Double,
    growth4q: Double,
    indicationFlag: Boolean,
    spikeFlag: Boolean,
    score: Double
)

object Candidate {

  def of(h: SignalHistory): Candidate =
    Candidate(
      h.rxcui,
      h.term,
      h.asOfQuarter,
      h.a,
      h.prr,
      h.chiSquare,
      h.rorLower,
      h.seriousShare,
      h.growth4q,
      h.indicationFlag,
      h.spikeFlag,
      h.score
    )
}

/** An example with the two sources of its label kept apart.
  *
  * @param becameLabeled
  *   the pair has a history row with status `labeled` within the horizon
  * @param warned
  *   a matching FDA warning is dated within the horizon
  * @param warnedBefore
  *   a matching FDA warning is dated in the example's quarter or earlier; such an example is left out,
  *   because the question is which signals are warned about later
  */
final case class SourcedExample(
    example: RankingExample,
    becameLabeled: Boolean,
    warned: Boolean,
    warnedBefore: Boolean
)

/** One ranker in one run. Row of `ops.ranking_metrics`.
  *
  * @param ranker
  *   `score`, `logistic`, `gbt` or `gbt_with_interactions`
  * @param prAuc
  *   average precision on the test set
  * @param prAucLower
  *   2.5th percentile of the bootstrap
  * @param prAucUpper
  *   97.5th percentile of the bootstrap
  * @param ratioToScore
  *   `prAuc` over the `prAuc` of the transparent score
  * @param prevalence
  *   `testPositives / testRows`: what a random ranking scores
  */
final case class RankingMetric(
    runId: String,
    ranker: String,
    trainThrough: String,
    horizonQuarters: Int,
    trainRows: Long,
    trainPositives: Long,
    testRows: Long,
    testPositives: Long,
    prAuc: Double,
    prAucLower: Double,
    prAucUpper: Double,
    ratioToScore: Double,
    prevalence: Double
)

/** The settings of `conf.d/V6.conf`.
  *
  * @param horizonQuarters
  *   an example is positive when it is labeled or warned about within this many quarters
  * @param trainThrough
  *   the last quarter whose outcomes the training set may know
  * @param countNoLabel
  *   also take a candidate that has no label to compare with (`no_label`) as an example. Off by default: the
  *   rule is then the brief's, unlabeled candidates only. On a machine without label tables every history row
  *   is `no_label`, and this is the only way to get examples
  */
final case class RankingSettings(
    horizonQuarters: Int,
    trainThrough: String,
    seed: Long,
    bootstrap: Int,
    countNoLabel: Boolean
)

object RankingSettings {

  def load(config: Config): RankingSettings =
    RankingSettings(
      config.getInt("medsignal.ranking.horizonQuarters"),
      config.getString("medsignal.ranking.trainThrough"),
      config.getLong("medsignal.ranking.seed"),
      config.getInt("medsignal.ranking.bootstrap"),
      config.getBoolean("medsignal.ranking.countNoLabel")
    )
}
