package medsignal.clean.cases

/** One FAERS case: its latest version. Row of `clean.case`, unique on `caseid`.
  *
  * @param primaryid
  *   the identifier of the version kept; the detail tables join on it
  * @param quarter
  *   the quarter the case was first received (`init_fda_dt`), falling back to the quarter of `fda_dt` and
  *   then to the quarter of the file. A case that is followed up later stays in its first quarter
  * @param receivedDate
  *   `fda_dt` of the version kept, when it is a usable date
  * @param dateIsPartial
  *   true when `fda_dt` gave only a year, or a year and a month
  * @param ageYears
  *   the age in years, when the age and its unit are usable and the result is between 0 and 120
  * @param sex
  *   `M` or `F`
  * @param country
  *   the country where the event occurred (`occr_country`)
  * @param reporterType
  *   the reporter's occupation code (`occp_cod`)
  */
final case class Case(
    caseid: Long,
    primaryid: Long,
    caseversion: Int,
    quarter: String,
    receivedDate: Option[java.sql.Date],
    dateIsPartial: Boolean,
    ageYears: Option[Double],
    sex: Option[String],
    country: Option[String],
    reporterType: Option[String]
)
