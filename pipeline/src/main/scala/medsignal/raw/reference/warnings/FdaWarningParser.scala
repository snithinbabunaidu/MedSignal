package medsignal.raw.reference.warnings

import java.sql.Date
import java.time.LocalDate
import java.time.format.{DateTimeFormatter, ResolverStyle}

import scala.util.{Failure, Success, Try}

import cats.data.ValidatedNel
import cats.syntax.all._
import com.phasmidsoftware.tableparser.core.parse.{CellParser, CellParsers, LineParser, StandardStringsParser}
import com.phasmidsoftware.tableparser.core.table.Header
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.formulary.FormularyParser.CsvRowConfig

/** What a warning may point at: the `rxcui` values and the `drugClass` values of the formulary. */
final case class WarningTargets(rxcuis: Set[String], drugClasses: Set[String])

object WarningTargets {
  def of(formulary: Seq[FormularyDrug]): WarningTargets =
    WarningTargets(formulary.map(_.rxcui).toSet, formulary.map(_.drugClass).toSet)
}

/** A line of the file that was not loaded, with its 1-based line number (the header is line 1). */
final case class RejectedWarning(line: Long, raw: String, reason: String)

/** The outcome of reading the file: every data line is in exactly one of the two lists. */
final case class LoadedWarnings(rows: Vector[FdaWarning], rejects: Vector[RejectedWarning])

/** Reads `fda_warnings.csv` with TableParser. Pure: no Spark, no files.
  *
  * `LineParser` splits a line into cells, the cell count is checked against the header, and a
  * `CellParser[FdaWarningLine]` builds the row as written, finding each column by its header name. The rules
  * for the six fields are then checked independently, so a line that breaks several of them is rejected once
  * with every reason.
  */
object FdaWarningParser extends CellParsers {

  type Checked[A] = ValidatedNel[String, A]

  val TermSeparator: Char = ';'

  private val dateFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)

  implicit val lineCellParser: CellParser[FdaWarningLine] = cellParser6(FdaWarningLine.apply _)

  /** The reader for one file, built from its header line: a line of text to the row as written. */
  def reader(header: String): String => Either[String, FdaWarningLine] = {
    val lineParser = LineParser.apply(CsvRowConfig)
    val typed = StandardStringsParser[FdaWarningLine]()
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
              written <- typed.parse(columns)(cells).toEither.left.map(_.getMessage)
            } yield written
    }
  }

  /** A line of text to a warning, or every reason it is not one, joined with "; ". */
  def parser(header: String, targets: WarningTargets): String => Either[String, FdaWarning] = {
    val read = reader(header)
    line =>
      read(line).flatMap(written => validate(written, targets).toEither.left.map(_.toList.mkString("; ")))
  }

  /** Every field rule, each checked on its own. */
  def validate(line: FdaWarningLine, targets: WarningTargets): Checked[FdaWarning] =
    (
      required("warningId", line.warningId),
      scope(line.scope),
      target(line.scope.trim, line.target, targets),
      terms(line.terms),
      date(line.warningDate),
      required("sourceUrl", line.sourceUrl)
    ).mapN(FdaWarning.apply)

  /** Split on `;`, each piece trimmed and upper-cased, empty pieces dropped. */
  def splitTerms(cell: String): Seq[String] =
    cell.split(TermSeparator).toSeq.map(_.trim.toUpperCase).filter(_.nonEmpty)

  /** `yyyy-MM-dd`, a real calendar date. */
  def parseDate(cell: String): Option[Date] =
    Try(LocalDate.parse(cell.trim, dateFormat)).toOption.map(Date.valueOf)

  /** Reads the whole file. `numbered` holds the data lines with their line numbers, in file order. A second
    * row with a `warningId` already seen is rejected as a duplicate.
    */
  def load(header: String, numbered: Seq[(Long, String)], targets: WarningTargets): LoadedWarnings = {
    val parse = parser(header, targets)
    val start = (LoadedWarnings(Vector.empty, Vector.empty), Set.empty[String])
    val (loaded, _) = numbered.foldLeft(start) { case ((acc, seen), (number, line)) =>
      parse(line) match {
        case Left(reason) => (acc.copy(rejects = acc.rejects :+ RejectedWarning(number, line, reason)), seen)
        case Right(warning) if seen(warning.warningId) =>
          (acc.copy(rejects = acc.rejects :+ RejectedWarning(number, line, "duplicate warningId")), seen)
        case Right(warning) => (acc.copy(rows = acc.rows :+ warning), seen + warning.warningId)
      }
    }
    loaded
  }

  private def required(field: String, value: String): Checked[String] =
    if (value.trim.isEmpty) s"missing $field".invalidNel else value.trim.validNel

  private def scope(value: String): Checked[String] =
    if (FdaWarning.scopes.contains(value.trim)) value.trim.validNel
    else s"scope '${value.trim}' is not drug or class".invalidNel

  /** The target must exist in the formulary: an `rxcui` for a drug, a `drugClass` for a class. With a scope
    * that is neither, only its presence can be checked.
    */
  private def target(scope: String, value: String, targets: WarningTargets): Checked[String] =
    required("target", value).andThen { name =>
      scope match {
        case FdaWarning.Drug if !targets.rxcuis(name) =>
          s"target '$name' is not a formulary rxcui".invalidNel
        case FdaWarning.Class if !targets.drugClasses(name) =>
          s"target '$name' is not a formulary drugClass".invalidNel
        case _ => name.validNel
      }
    }

  private def terms(value: String): Checked[Seq[String]] = {
    val pieces = splitTerms(value)
    if (pieces.isEmpty) "no terms".invalidNel else pieces.validNel
  }

  private def date(value: String): Checked[Date] =
    parseDate(value).toValidNel(s"warningDate '${value.trim}' is not yyyy-MM-dd")

  private def trimEnd(line: String): String = line.stripSuffix("\r")
}
