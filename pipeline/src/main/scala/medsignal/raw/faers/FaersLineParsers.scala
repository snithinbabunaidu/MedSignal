package medsignal.raw.faers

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

/** The cells of one line that a table reads, still as text. TableParser fills these by header name, so the
  * field names are the FAERS column names; the field rules in [[FaersLineParsers]] turn them into rows. Each
  * has at most 13 fields, which is as many as TableParser can map.
  */
final case class DemoCells(
    primaryid: String,
    caseid: String,
    caseversion: String,
    fda_dt: Option[String],
    init_fda_dt: Option[String],
    event_dt: Option[String],
    age: Option[String],
    age_cod: Option[String],
    sex: Option[String],
    occr_country: Option[String],
    occp_cod: Option[String]
)

final case class DrugCells(
    primaryid: String,
    caseid: String,
    drug_seq: String,
    role_cod: String,
    drugname: String,
    prod_ai: Option[String]
)

final case class ReacCells(primaryid: String, caseid: String, pt: String)

final case class OutcCells(primaryid: String, caseid: String, outc_cod: String)

final case class IndiCells(primaryid: String, caseid: String, indi_drug_seq: String, indi_pt: String)

final case class DeletedCells(caseid: String)

/** Line parsers for the FAERS files, built on TableParser 1.7.2. Pure: no Spark, no files.
  *
  * A line is checked in two stages. First its structure: TableParser's `LineParser` splits it and the number
  * of cells is compared with the header; a structural fault is reported alone. Then TableParser maps the
  * cells to a `...Cells` case class by header name, and the field rules, which do not depend on each other,
  * are combined with `ValidatedNel`, so a line that breaks several rules is rejected once with every reason,
  * in field order, joined by "; ".
  *
  * Build a parser where it is used: it holds a `LineParser`, which is not serializable, so it cannot be built
  * on the driver and shipped to executors.
  */
object FaersLineParsers extends CellParsers {

  /** FAERS lines are `$`-delimited with no quoting. TableParser always tries a quoted cell and a list cell
    * before a plain one, so the quote, list separator and list brackets are set to control characters that do
    * not occur in the files. A double quote, a brace, a bar or a comma is then an ordinary character.
    */
  object FaersRowConfig extends DefaultRowConfig {
    override val delimiter: Regex = """\$""".r
    override val string: Regex = """[^$]*""".r
    override val quote: Char = 0.toChar
    override val listSep: Char = 1.toChar
    override val listEnclosure: String = s"${2.toChar}${3.toChar}"
  }

  /** The result of the field rules for one value: the value, or every reason it is not acceptable. */
  type Checked[A] = ValidatedNel[String, A]

  val BlankLine: String = "blank line"
  val UnreadableLine: String = "unreadable line"

  val DemoColumns: Seq[String] = Seq(
    "primaryid",
    "caseid",
    "caseversion",
    "fda_dt",
    "init_fda_dt",
    "event_dt",
    "age",
    "age_cod",
    "sex",
    "occr_country",
    "occp_cod"
  )
  val DrugColumns: Seq[String] = Seq("primaryid", "caseid", "drug_seq", "role_cod", "drugname", "prod_ai")
  val ReacColumns: Seq[String] = Seq("primaryid", "caseid", "pt")
  val OutcColumns: Seq[String] = Seq("primaryid", "caseid", "outc_cod")
  val IndiColumns: Seq[String] = Seq("primaryid", "caseid", "indi_drug_seq", "indi_pt")
  val DeletedColumns: Seq[String] = Seq("caseid")

  /** Other spellings of a column name that the FDA has used, mapped to the name this code reads. */
  val ColumnAliases: Map[String, String] = Map("outc_code" -> "outc_cod")

  /** An empty cell is `None`. Defined before the row parsers below, which use it. */
  implicit val optionalText: CellParser[Option[String]] = cellParserOptionNonEmptyString

  implicit val demoCells: CellParser[DemoCells] = cellParser11(DemoCells.apply _)
  implicit val drugCells: CellParser[DrugCells] = cellParser6(DrugCells.apply _)
  implicit val reacCells: CellParser[ReacCells] = cellParser3(ReacCells.apply _)
  implicit val outcCells: CellParser[OutcCells] = cellParser3(OutcCells.apply _)
  implicit val indiCells: CellParser[IndiCells] = cellParser4(IndiCells.apply _)
  implicit val deletedCells: CellParser[DeletedCells] = cellParser1(DeletedCells.apply _)

  def demo(header: String, quarter: String): String => Either[String, FaersDemo] =
    lines[DemoCells, FaersDemo](header, DemoColumns) { c =>
      (
        wholeLong("primaryid", c.primaryid),
        wholeLong("caseid", c.caseid),
        wholeInt("caseversion", c.caseversion)
      )
        .mapN { (primaryid, caseid, caseversion) =>
          FaersDemo(
            primaryid,
            caseid,
            caseversion,
            c.fda_dt,
            c.init_fda_dt,
            c.event_dt,
            c.age.flatMap(number),
            c.age_cod,
            c.sex,
            c.occr_country,
            c.occp_cod,
            quarter
          )
        }
    }

  def drug(header: String, quarter: String): String => Either[String, FaersDrug] =
    lines[DrugCells, FaersDrug](header, DrugColumns) { c =>
      (
        wholeLong("primaryid", c.primaryid),
        wholeLong("caseid", c.caseid),
        wholeInt("drug_seq", c.drug_seq),
        present("role_cod", c.role_cod),
        present("drugname", c.drugname)
      ).mapN(FaersDrug(_, _, _, _, _, c.prod_ai, quarter))
    }

  def reac(header: String, quarter: String): String => Either[String, FaersReac] =
    lines[ReacCells, FaersReac](header, ReacColumns) { c =>
      (wholeLong("primaryid", c.primaryid), wholeLong("caseid", c.caseid), present("pt", c.pt))
        .mapN(FaersReac(_, _, _, quarter))
    }

  def outc(header: String, quarter: String): String => Either[String, FaersOutc] =
    lines[OutcCells, FaersOutc](header, OutcColumns) { c =>
      (wholeLong("primaryid", c.primaryid), wholeLong("caseid", c.caseid), present("outc_cod", c.outc_cod))
        .mapN(FaersOutc(_, _, _, quarter))
    }

  def indi(header: String, quarter: String): String => Either[String, FaersIndi] =
    lines[IndiCells, FaersIndi](header, IndiColumns) { c =>
      (
        wholeLong("primaryid", c.primaryid),
        wholeLong("caseid", c.caseid),
        wholeInt("indi_drug_seq", c.indi_drug_seq),
        present("indi_pt", c.indi_pt)
      ).mapN(FaersIndi(_, _, _, _, quarter))
    }

  /** A deleted-case list has one case id per line and no header of its own, so `header` is not used: the line
    * is read as a table with the single column `caseid`.
    */
  def deleted(header: String, quarter: String): String => Either[String, FaersDeleted] =
    lines[DeletedCells, FaersDeleted](DeletedColumns.mkString("$"), DeletedColumns) { c =>
      wholeLong("caseid", c.caseid).map(FaersDeleted(_, quarter))
    }

  /** The column names of a header line: trimmed, lower-cased, other spellings replaced. */
  def columnNames(header: String): Either[String, Seq[String]] =
    columnNames(LineParser.apply(FaersRowConfig), header)

  /** The names in `required` that the header does not have. A missing column is a change of file format, not
    * a bad row: the caller fails the whole file.
    */
  def missingColumns(header: String, required: Seq[String]): Either[String, Seq[String]] =
    columnNames(header).map(names => required.filterNot(names.contains))

  /** True for a line with no text on it. */
  def isBlank(line: String): Boolean = line.trim.isEmpty

  /** A whole number, with outer whitespace ignored. */
  def wholeLong(column: String, text: String): Checked[Long] =
    if (isBlank(text)) s"missing $column".invalidNel
    else text.trim.toLongOption.toValidNel(s"bad $column: $text")

  def wholeInt(column: String, text: String): Checked[Int] =
    if (isBlank(text)) s"missing $column".invalidNel
    else text.trim.toIntOption.toValidNel(s"bad $column: $text")

  /** Text that must be there. The value is kept as received. */
  def present(column: String, text: String): Checked[String] =
    if (isBlank(text)) s"missing $column".invalidNel else text.validNel

  /** A finite number, or nothing: text that is not a number is not an error here. */
  def number(text: String): Option[Double] =
    text.trim.toDoubleOption.filter(d => !d.isNaN && !d.isInfinity)

  private def columnNames(lineParser: LineParser, header: String): Either[String, Seq[String]] =
    lineParser
      .parseRow((trimEnd(header), -1))
      .toEither
      .left
      .map(_ => "unreadable header")
      .map(_.map { name =>
        val lower = name.trim.toLowerCase
        ColumnAliases.getOrElse(lower, lower)
      })

  /** The parser for one file: structure first, then TableParser's mapping by header name, then `rules`. */
  private def lines[C: CellParser, T](header: String, required: Seq[String])(
      rules: C => Checked[T]
  ): String => Either[String, T] = {
    val lineParser = LineParser.apply(FaersRowConfig)
    val typed = StandardStringsParser[C]()
    val usable = columnNames(lineParser, header).flatMap { names =>
      required.filterNot(names.contains) match {
        case Seq()   => Right(names)
        case missing => Left(s"missing column ${missing.mkString(", ")}")
      }
    }
    usable match {
      case Left(message) => _ => Left(s"header: $message")
      case Right(names)  =>
        val columns = Header.create(names: _*)
        val expected = names.length
        line => {
          val text = trimEnd(line)
          if (isBlank(text)) Left(BlankLine)
          else
            for {
              cells <- lineParser.parseRow((text, 0)).toEither.left.map(_ => UnreadableLine)
              _ <- Either.cond(
                cells.length == expected,
                (),
                s"expected $expected fields, found ${cells.length}"
              )
              read <- typed
                .parse(columns)(cells)
                .toEither
                .left
                .map(e => Option(e.getMessage).getOrElse(e.getClass.getName))
              row <- rules(read).toEither.left.map(_.toList.mkString("; "))
            } yield row
        }
    }
  }

  /** FAERS files end lines with CR LF. Spark removes both; other readers may leave the CR. */
  private def trimEnd(line: String): String = line.stripSuffix("\r")
}
