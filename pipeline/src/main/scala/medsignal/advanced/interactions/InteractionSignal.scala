package medsignal.advanced.interactions

/** A reaction reported with two formulary drugs together. Row of `results.InteractionSignal`, unique on
  * (`rxcuiA`, `rxcuiB`, `term`), with `rxcuiA < rxcuiB`.
  *
  * "Together" means both drugs are listed as suspect in the same report. That is co-reporting; it is not
  * evidence that the drugs interact.
  *
  * @param pairCases
  *   cases with both drugs, `a + b`
  * @param a
  *   cases with both drugs and the reaction
  * @param c
  *   cases with the reaction and not both drugs
  * @param prrA
  *   the PRR of drug A alone with the reaction, over all of its cases, those with drug B included; `None`
  *   when it is not defined
  * @param interactionRatio
  *   `pairPrr` over the higher of the two single-drug PRRs; `None` when neither is defined
  */
final case class InteractionSignal(
    rxcuiA: String,
    rxcuiB: String,
    term: String,
    pairCases: Long,
    a: Long,
    b: Long,
    c: Long,
    d: Long,
    pairPrr: Double,
    chiSquare: Double,
    prrA: Option[Double],
    prrB: Option[Double],
    interactionRatio: Option[Double]
)

/** A drug pair with the reaction that sets it furthest apart from its two drugs taken alone. */
final case class TopPair(
    rxcuiA: String,
    rxcuiB: String,
    bestTerm: String,
    interactionRatio: Double,
    pairPrr: Double,
    a: Long,
    pairCases: Long
)

/** Every count the statistics of one pair and reaction are computed from.
  *
  * @param termCases
  *   all cases with the reaction
  * @param casesA
  *   all cases with drug A
  * @param casesAWithTerm
  *   cases with drug A and the reaction
  * @param total
  *   all cases
  */
final case class PairReactionCounts(
    rxcuiA: String,
    rxcuiB: String,
    term: String,
    pairCases: Long,
    a: Long,
    termCases: Long,
    casesA: Long,
    casesAWithTerm: Long,
    casesB: Long,
    casesBWithTerm: Long,
    total: Long
)
