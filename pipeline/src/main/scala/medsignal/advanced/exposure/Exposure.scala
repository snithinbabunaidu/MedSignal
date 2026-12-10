package medsignal.advanced.exposure

/** FAERS reports of a drug beside its Medicare Part D claims in one year. Row of results `Exposure`, unique
  * on (`rxcui`, `year`). There is a row only for a year that has both Part D claims and at least one report.
  *
  * The rate is a rough scale, not a rate in any population: Part D covers Medicare patients only, FAERS
  * reports come from all patients and many countries, and most events are never reported.
  *
  * @param year
  *   the Part D data year, and the year of the quarter the cases were first received
  * @param totalClaims
  *   the Part D claims of every brand line whose generic name resolves to this ingredient; a combination
  *   product gives its claims to each of its ingredients
  * @param reportsPer100kClaims
  *   distinct FAERS cases of the drug in that year, times 100,000, over `totalClaims`; empty when the claims
  *   are below `medsignal.exposure.minClaims`
  */
final case class Exposure(rxcui: String, year: Int, totalClaims: Long, reportsPer100kClaims: Option[Double])

/** The same for one signal: only the cases that have both the drug and the reaction. Row of results
  * `SignalExposure`, unique on (`rxcui`, `term`, `year`).
  */
final case class SignalExposure(rxcui: String, term: String, year: Int, reportsPer100kClaims: Option[Double])
