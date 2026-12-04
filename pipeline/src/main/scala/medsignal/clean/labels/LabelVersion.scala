package medsignal.clean.labels

import java.sql.Date

/** One version of one label. Row of `clean.label_version`, unique on (`setId`, `version`).
  *
  * @param rxcui
  *   the ingredient; for a combination label, its formulary ingredient (else the lowest `rxcui` as a number)
  * @param isSingleIngredient
  *   every active ingredient resolved to the same `rxcui`
  * @param isReference
  *   set on every version of the reference `setId` of the ingredient (contracts.md decision 13)
  */
final case class LabelVersion(
    setId: String,
    version: Int,
    rxcui: String,
    effectiveDate: Date,
    isBrand: Boolean,
    isSingleIngredient: Boolean,
    isReference: Boolean
)
