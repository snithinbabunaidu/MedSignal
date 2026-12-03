package medsignal.raw.reference.formulary

/** One ingredient the hospital stocks. Row of `raw.formulary` and of `data/reference/formulary.csv`.
  *
  * @param rxcui
  *   the RxNorm ingredient identifier (term type IN)
  * @param ingredient
  *   the RxNorm name, lower case
  * @param drugClass
  *   one of `FormularyDrug.classes`
  * @param reason
  *   why it is on the list
  */
final case class FormularyDrug(rxcui: String, ingredient: String, drugClass: String, reason: String)

object FormularyDrug {

  /** The allowed values of `drugClass`, spelled exactly. */
  val classes: Seq[String] = Seq(
    "SGLT2 inhibitor",
    "DPP-4 inhibitor",
    "Fluoroquinolone",
    "Sleep drug",
    "Gabapentinoid",
    "Asthma and allergy",
    "Hospital common"
  )
}
