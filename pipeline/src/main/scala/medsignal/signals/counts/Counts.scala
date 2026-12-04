package medsignal.signals.counts

/** Distinct cases of one formulary drug with one reaction in one quarter. Row of results `AdverseEventStat`,
  * unique on (`rxcui`, `term`, `quarter`). A row exists only for a quarter with at least one case.
  *
  * @param seriousCases
  *   the cases among `cases` with any outcome code
  * @param deathCases
  *   the cases among `cases` with the outcome `DE`
  * @param cumulativeCases
  *   the cases up to and including this quarter
  */
final case class AdverseEventStat(
    rxcui: String,
    term: String,
    quarter: String,
    cases: Long,
    seriousCases: Long,
    deathCases: Long,
    cumulativeCases: Long
)

/** Cases in one quarter with the drug as a suspect, for every resolved drug. Key (`rxcui`, `quarter`). */
final case class DrugQuarterTotal(rxcui: String, quarter: String, cases: Long)

/** Cases in one quarter that report the term, whatever the drugs. Key (`term`, `quarter`). */
final case class ReactionQuarterTotal(term: String, quarter: String, cases: Long)

/** All cases of one quarter. Key `quarter`. */
final case class QuarterTotal(quarter: String, cases: Long)
