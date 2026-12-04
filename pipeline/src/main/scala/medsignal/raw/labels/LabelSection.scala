package medsignal.raw.labels

/** Row of `raw.label_section`. The labels module writes the same fields; `label_section.ddl` ties the two. */
final case class LabelSection(
    setId: String,
    version: Int,
    effectiveDate: String,
    title: String,
    activeIngredients: Seq[String],
    isBrand: Boolean,
    loinc: String,
    sectionTitle: Option[String],
    text: String
)

object LabelSection {

  /** The fields a line must have; a null in any other field has a meaning. */
  val required: Seq[String] = Seq("setId", "version", "effectiveDate", "title", "isBrand", "loinc", "text")
}
