package medsignal.raw.reference.warnings

import java.sql.Date

/** One safety warning the FDA issued for a formulary drug or class. Row of `raw.fda_warning`.
  *
  * @param warningId
  *   unique slug, for example `2015-sglt2-ketoacidosis`
  * @param scope
  *   `drug` or `class`
  * @param target
  *   for `drug` the formulary `rxcui`; for `class` the formulary `drugClass`
  * @param terms
  *   the reaction terms the warning is about, upper case
  * @param warningDate
  *   the date the FDA first published the warning
  * @param sourceUrl
  *   the FDA page
  */
final case class FdaWarning(
    warningId: String,
    scope: String,
    target: String,
    terms: Seq[String],
    warningDate: Date,
    sourceUrl: String
)

object FdaWarning {
  val Drug: String = "drug"
  val Class: String = "class"

  /** The allowed values of `scope`. */
  val scopes: Seq[String] = Seq(Drug, Class)
}

/** A row of `data/reference/fda_warnings.csv` as written: six text cells, named as the header names them. */
final case class FdaWarningLine(
    warningId: String,
    scope: String,
    target: String,
    terms: String,
    warningDate: String,
    sourceUrl: String
)
