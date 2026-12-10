package medsignal.publish.trials

/** Row of `results.TrialEvidence`, unique on (`rxcui`, `term`): what the posted results of clinical trials
  * say about one drug and one reaction.
  *
  * @param term
  *   normalized as FAERS terms are: trimmed, upper case, single spaces
  * @param trials
  *   distinct `nctId`
  * @param affected
  *   participants with the reaction, summed over the drug's arms
  * @param atRisk
  *   participants at risk, summed over the same arms
  * @param seriousTrials
  *   distinct `nctId` that report the reaction as serious
  * @param exampleNctId
  *   the trial with the most affected; ties go to the smallest `nctId`
  */
final case class TrialEvidence(
    rxcui: String,
    term: String,
    trials: Long,
    affected: Long,
    atRisk: Long,
    seriousTrials: Long,
    exampleNctId: String
)

/** How well the trial terms meet the FAERS terms, by exact normalized term only.
  *
  * @param signalShare
  *   share of `results.Signal` pairs with a `TrialEvidence` row
  * @param termShare
  *   share of distinct evidence terms equal to a term of `results.Signal`
  */
final case class MatchRate(signals: Long, signalsWithEvidence: Long, terms: Long, termsMatched: Long) {
  def signalShare: Option[Double] = if (signals == 0) None else Some(signalsWithEvidence.toDouble / signals)
  def termShare: Option[Double] = if (terms == 0) None else Some(termsMatched.toDouble / terms)
}
