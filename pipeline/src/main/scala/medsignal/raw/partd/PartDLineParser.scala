package medsignal.raw.partd

import scala.util.matching.Regex

import cats.syntax.all._
import com.phasmidsoftware.tableparser.core.parse.{DefaultRowConfig, LineParser}

/** What one data line of the file turned into. */
sealed trait LineResult

/** An `Overall` line: one row per year that has a claims count. May be empty. */
final case class Rows(rows: Seq[PartDDrug]) extends LineResult

/** A line for one manufacturer of a brand. Skipped by design and counted: the brand's `Overall` line already
  * holds the total, so loading both would count claims twice.
  */
case object ManufacturerDetail extends LineResult

/** A line that could not be loaded; it becomes a reject. */
final case class Bad(reason: String) extends LineResult

/** Turns a line of the Part D file into rows. Pure: no Spark, no files.
  *
  * TableParser's `LineParser` splits the line into cells (it handles quoted fields, which drug names with a
  * comma need). The columns are not known at compile time, because their names end in a year, so the cells
  * are looked up by the positions a [[PartDHeader]] found, not through a typed `CellParser`.
  */
object PartDLineParser {

  /** Comma-separated with double-quoted fields, which is TableParser's default. Its list cells (`{a|b}`) are
    * not used by this file, so the list separator and brackets are set to control characters that do not
    * occur; a name that starts with a brace is then ordinary text.
    */
  object PartDRowConfig extends DefaultRowConfig {
    override val listSep: Char = '\u0001'
    override val listEnclosure: String = "\u0002\u0003"
  }

  /** The `Mftr_Name` value of the line that totals a brand across its manufacturers. */
  val Overall: String = "Overall"

  private val Whole: Regex = """(\d+)(?:\.0+)?""".r
  private val Grouped: Regex = """(\d{1,3}(?:,\d{3})+)(?:\.0+)?""".r

  /** Splits a line into cells. Build it where it is used: it holds a `LineParser`, which is not serializable,
    * so it cannot be built on the driver and shipped to executors.
    */
  def splitter(): String => Either[String, Seq[String]] = {
    val lineParser = LineParser.apply(PartDRowConfig)
    line => lineParser.parseRow((line.stripSuffix("\r"), 0)).toEither.left.map(_ => "unreadable line")
  }

  /** The parser for one file. Build it once per partition and apply it to every line. */
  def parser(h: PartDHeader): String => LineResult = {
    val split = splitter()
    line => split(line).fold(Bad(_), cells => fromCells(h, cells.toVector))
  }

  /** Parses a single line. For many lines use [[parser]], which builds the line splitter once. */
  def parse(h: PartDHeader)(line: String): LineResult = parser(h)(line)

  def fromCells(h: PartDHeader, cells: Vector[String]): LineResult =
    if (cells.length != h.fieldCount) Bad(s"expected ${h.fieldCount} fields, found ${cells.length}")
    else if (!cells(h.manufacturer).trim.equalsIgnoreCase(Overall)) ManufacturerDetail
    else {
      val rows = for {
        generic <- required(PartDHeader.GenericColumn, cells(h.generic))
        brand <- required(PartDHeader.BrandColumn, cells(h.brand))
        perYear <- h.years.toList.traverse(yearRow(generic, brand, cells))
      } yield perYear.flatten
      rows.fold(Bad(_), Rows(_))
    }

  /** A whole number, as CMS writes counts: digits, optionally with thousands separators or a zero fraction.
    */
  def wholeNumber(text: String): Option[Long] = text.trim match {
    case Whole(digits)   => digits.toLongOption
    case Grouped(digits) => digits.replace(",", "").toLongOption
    case _               => None
  }

  /** No row for a year with a blank claims cell: the drug had no data that year. */
  private def yearRow(generic: String, brand: String, cells: Vector[String])(
      columns: YearColumns
  ): Either[String, Option[PartDDrug]] = {
    val claims = cells(columns.claims).trim
    if (claims.isEmpty) Right(None)
    else
      wholeNumber(claims)
        .toRight(s"bad Tot_Clms_${columns.year}: $claims")
        .map(count =>
          Some(PartDDrug(columns.year, generic, brand, count, wholeNumber(cells(columns.beneficiaries))))
        )
  }

  private def required(column: String, value: String): Either[String, String] =
    Either.cond(value.trim.nonEmpty, value.trim, s"missing $column")
}
