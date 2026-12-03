package medsignal.raw.reference.formulary

import scala.util.{Failure, Success}
import scala.util.matching.Regex

import cats.data.ValidatedNel
import cats.syntax.all._
import com.phasmidsoftware.tableparser.core.parse.{
  CellParser,
  CellParsers,
  DefaultRowConfig,
  LineParser,
  StandardStringsParser
}
import com.phasmidsoftware.tableparser.core.table.Header

/** A line of the file that was not loaded, with its 1-based line number (the header is line 1). */
final case class RejectedLine(line: Long, raw: String, reason: String)

/** The outcome of reading the file: every data line is in exactly one of the two lists. */
final case class LoadedFormulary(rows: Vector[FormularyDrug], rejects: Vector[RejectedLine])

/** Reads `formulary.csv` with TableParser. Pure: no Spark, no files.
  *
  * `LineParser` splits a line into cells, the cell count is checked against the header, and a
  * `CellParser[FormularyDrug]` builds the row, finding each column by its header name.
  */
object FormularyParser extends CellParsers {

  /** Plain comma-separated text: the file has no quoting and no list cells, so TableParser's quote, list
    * separator and list brackets are set to control characters that do not occur.
    */
  object CsvRowConfig extends DefaultRowConfig {
    override val delimiter: Regex = ",".r
    override val string: Regex = "[^,]*".r
    override val quote: Char = '\u0000'
    override val listSep: Char = '\u0001'
    override val listEnclosure: String = "\u0002\u0003"
  }

  implicit val drugParser: CellParser[FormularyDrug] = cellParser4(FormularyDrug.apply _)

  /** The parser for one file, built from its header line. A failure carries every reason, joined with "; ".
    */
  def parser(header: String): String => Either[String, FormularyDrug] = {
    val lineParser = LineParser.apply(CsvRowConfig)
    val typed = StandardStringsParser[FormularyDrug]()
    lineParser.parseRow((trimEnd(header), -1)) match {
      case Failure(e)     => _ => Left(s"unreadable header: ${e.getMessage}")
      case Success(names) =>
        val columns = Header.create(names: _*)
        val expected = names.length
        line =>
          if (line.trim.isEmpty) Left("blank line")
          else
            for {
              cells <- lineParser.parseRow((trimEnd(line), 0)).toEither.left.map(_.getMessage)
              _ <- Either.cond(
                cells.length == expected,
                (),
                s"expected $expected fields, found ${cells.length}"
              )
              drug <- typed.parse(columns)(cells).toEither.left.map(_.getMessage)
              checked <- validate(drug)
            } yield checked
    }
  }

  /** The three required fields are checked independently, so a row missing two of them reports both. */
  def validate(drug: FormularyDrug): Either[String, FormularyDrug] =
    (
      required("rxcui", drug.rxcui),
      required("ingredient", drug.ingredient),
      required("drugClass", drug.drugClass)
    )
      .mapN((_, _, _) => drug)
      .toEither
      .left
      .map(_.toList.mkString("; "))

  /** Reads the whole file. `numbered` holds the data lines with their line numbers, in file order. A second
    * row with an `rxcui` already seen is rejected as a duplicate.
    */
  def load(header: String, numbered: Seq[(Long, String)]): LoadedFormulary = {
    val parse = parser(header)
    val start = (LoadedFormulary(Vector.empty, Vector.empty), Set.empty[String])
    val (loaded, _) = numbered.foldLeft(start) { case ((acc, seen), (number, line)) =>
      parse(line) match {
        case Left(reason) => (acc.copy(rejects = acc.rejects :+ RejectedLine(number, line, reason)), seen)
        case Right(drug) if seen(drug.rxcui) =>
          (acc.copy(rejects = acc.rejects :+ RejectedLine(number, line, "duplicate rxcui")), seen)
        case Right(drug) => (acc.copy(rows = acc.rows :+ drug), seen + drug.rxcui)
      }
    }
    loaded
  }

  private def required(field: String, value: String): ValidatedNel[String, String] =
    if (value.trim.isEmpty) s"missing $field".invalidNel else value.validNel

  private def trimEnd(line: String): String = line.stripSuffix("\r")
}
