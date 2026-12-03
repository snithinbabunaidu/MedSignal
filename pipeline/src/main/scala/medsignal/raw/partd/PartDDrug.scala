package medsignal.raw.partd

/** Row of `raw.partd_drug`: Medicare Part D claims for one brand line in one year.
  *
  * `genericName` and `brandName` are as written in the file, with outer whitespace trimmed. Several brands
  * share a generic name, so (`year`, `genericName`) is not unique. `totalBeneficiaries` is empty when CMS
  * left the cell blank.
  */
final case class PartDDrug(
    year: Int,
    genericName: String,
    brandName: String,
    totalClaims: Long,
    totalBeneficiaries: Option[Long]
)
