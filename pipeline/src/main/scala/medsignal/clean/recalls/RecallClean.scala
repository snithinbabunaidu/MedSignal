package medsignal.clean.recalls

import java.sql.Date

import medsignal.common.Reject

/** One drug recall. Row of `clean.recall`, unique on `recallNumber`.
  *
  * @param rxcui
  *   the ingredient named in the product text, resolved through `DrugIdentity`; empty when nothing resolved
  * @param reason
  *   `reason_for_recall` as published
  * @param productText
  *   `product_description` as published
  * @param sourceUrl
  *   the openFDA query that returns this recall
  */
final case class RecallClean(
    recallNumber: String,
    rxcui: Option[String],
    classification: String,
    status: String,
    reason: String,
    productText: String,
    firm: String,
    initiationDate: Option[Date],
    reportDate: Date,
    terminationDate: Option[Date],
    sourceUrl: String
)

/** A raw recall after validation: exactly one of the two is set. Spark has no encoder for `Either`. */
final case class CheckedRecall(row: Option[RecallClean], reject: Option[Reject])

/** One name candidate taken from a recall's product text. `position` is its place in
  * `ProductText.candidates`, 0 first.
  */
final case class RecallCandidate(recallNumber: String, position: Int, name: String)

/** An ingredient found for a recall through the candidate at `position`. */
final case class RecallIngredient(recallNumber: String, position: Int, rxcui: String)

/** The ingredient chosen for a recall. */
final case class RecallRxcui(recallNumber: String, rxcui: String)
