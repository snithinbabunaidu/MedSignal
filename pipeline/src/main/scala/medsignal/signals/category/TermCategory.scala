package medsignal.signals.category

/** The category of a reaction term that does not describe a clinical reaction. Row of results `TermCategory`,
  * unique on `term`. A term without a row is clinical.
  */
final case class TermCategory(term: String, category: String)

object TermCategory {

  val Categories: Set[String] =
    Set("product_use", "efficacy", "device", "product_quality", "abuse_misuse", "exposure", "no_event")
}
