package medsignal.spike.tableparser

import scala.util.{Failure, Success, Try}

/**
 * Spike copy of the `FaersDrug` fields in contracts.md, without `quarter`.
 * Field names are the FAERS header names, so TableParser finds each column by name.
 */
final case class DrugRow(
    primaryid: Long,
    caseid: Long,
    drug_seq: Int,
    role_cod: String,
    drugname: String,
    prod_ai: Option[String]
)

/**
 * "Row or error" in a shape Spark can encode. Spark has no encoder for `Either` or `Try`,
 * so exactly one of the two fields is set.
 */
final case class Parsed(row: Option[DrugRow], error: Option[String])

object Parsed {
  def from(result: Try[DrugRow]): Parsed = result match {
    case Success(row) => Parsed(Some(row), None)
    case Failure(e)   => Parsed(None, Some(Option(e.getMessage).getOrElse(e.getClass.getName)))
  }
}

/** A parsed line with its 1-based line number in the file (the header is line 1) and its text. */
final case class NumberedParsed(line: Long, raw: String, row: Option[DrugRow], error: Option[String])
