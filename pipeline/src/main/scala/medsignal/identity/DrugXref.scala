package medsignal.identity

/** One ingredient of one drug name string. Row of `clean.drug_xref`, unique on (`rawName`, `rxcui`).
  *
  * A combination product has one row per ingredient. A string that could not be resolved has a single row
  * with `rxcui` empty and method `none`.
  *
  * @param rawName
  *   always `DrugNames.key` of the original string
  * @param rxcui
  *   the RxNorm ingredient identifier
  * @param method
  *   one of `override`, `prod_ai`, `exact`, `stripped`, `none`
  * @param confidence
  *   fixed per method: see `Resolver.confidence`
  */
final case class DrugXref(rawName: String, rxcui: Option[String], method: String, confidence: Double)

/** A drug name to resolve, with the active-ingredient text FAERS gives for it when there is one. */
final case class NameCandidate(rawName: String, prodAi: Option[String])
