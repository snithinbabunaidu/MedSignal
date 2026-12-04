package medsignal.raw.faers

/** Rows of the six FAERS raw tables, as received: no upper-casing, no date parsing, no deduplication.
  *
  * Field names are the FAERS header names. `quarter` is the folder the file came from (for example `2024Q3`),
  * not a column of the file; every table is partitioned by it. Dates stay text.
  */
final case class FaersDemo(
    primaryid: Long,
    caseid: Long,
    caseversion: Int,
    fda_dt: Option[String],
    init_fda_dt: Option[String],
    event_dt: Option[String],
    age: Option[Double],
    age_cod: Option[String],
    sex: Option[String],
    occr_country: Option[String],
    occp_cod: Option[String],
    quarter: String
)

final case class FaersDrug(
    primaryid: Long,
    caseid: Long,
    drug_seq: Int,
    role_cod: String,
    drugname: String,
    prod_ai: Option[String],
    quarter: String
)

final case class FaersReac(primaryid: Long, caseid: Long, pt: String, quarter: String)

final case class FaersOutc(primaryid: Long, caseid: Long, outc_cod: String, quarter: String)

final case class FaersIndi(
    primaryid: Long,
    caseid: Long,
    indi_drug_seq: Int,
    indi_pt: String,
    quarter: String
)

/** A case the FDA deleted. `quarter` is the quarter whose zip carried the list the case is on. */
final case class FaersDeleted(caseid: Long, quarter: String)
