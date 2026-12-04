package medsignal.identity

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters._
import scala.util.Try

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

/** One line of `drug_overrides.csv`: a raw name and one of its ingredients. A product with two ingredients
  * has two lines.
  */
final case class OverrideRow(rawName: String, rxcui: String, note: String)

/** Reads the override file, `data/reference/drug_overrides.csv`, header `rawName,rxcui,note`, with
  * TableParser. A name that contains a comma is written in double quotes.
  *
  * The file is kept by hand and an override always wins, so a line that cannot be read stops the run with
  * every bad line named; it is not skipped.
  */
object Overrides extends CellParsers {

  val FileName: String = "drug_overrides.csv"

  val Columns: Seq[String] = Seq("rawName", "rxcui", "note")

  /** Comma-separated with double-quoted fields, which is TableParser's default. Its list cells are switched
    * off by setting the list separator and brackets to control characters that do not occur.
    */
  object OverrideRowConfig extends DefaultRowConfig {
    override val listSep: Char = 1.toChar
    override val listEnclosure: String = s"${2.toChar}${3.toChar}"
  }

  implicit val rowParser: CellParser[OverrideRow] = cellParser3(OverrideRow.apply _)

  /** From `DrugNames.key` of the raw name to its ingredients, in file order. A missing file is no overrides.
    */
  def read(path: Path): Either[String, Map[String, Seq[String]]] =
    if (!Files.exists(path)) Right(Map.empty)
    else
      Try(Files.readAllLines(path, UTF_8).asScala.toList).toEither.left
        .map(e => s"cannot read $path: ${e.getMessage}")
        .flatMap(lines => parse(lines).left.map(message => s"$path: $message"))
        .map(byName)

  def byName(rows: Seq[OverrideRow]): Map[String, Seq[String]] =
    rows
      .groupMap(row => DrugNames.key(row.rawName))(_.rxcui.trim)
      .view
      .mapValues(_.distinct)
      .toMap

  /** The rows of the file, given all of its lines. Blank lines are ignored. Every bad line is reported. */
  def parse(lines: Seq[String]): Either[String, Seq[OverrideRow]] = lines.toList match {
    case Nil            => Left("the file is empty: it must have a header line")
    case header :: data =>
      val lineParser = LineParser.apply(OverrideRowConfig)
      val typed = StandardStringsParser[OverrideRow]()
      lineParser
        .parseRow((header.stripSuffix("\r"), -1))
        .toEither
        .left
        .map(_ => "unreadable header")
        .flatMap { names =>
          Columns.filterNot(c => names.exists(_.trim.equalsIgnoreCase(c))) match {
            case missing if missing.nonEmpty => Left(s"missing column ${missing.mkString(", ")}")
            case _                           =>
              val columns = Header.create(names.map(_.trim): _*)
              val expected = names.length
              def row(line: String, number: Int): ValidatedNel[String, OverrideRow] = {
                val parsed = for {
                  cells <- lineParser
                    .parseRow((line.stripSuffix("\r"), 0))
                    .toEither
                    .left
                    .map(_ => "unreadable line")
                  _ <- Either.cond(
                    cells.length == expected,
                    (),
                    s"expected $expected fields, found ${cells.length}"
                  )
                  read <- typed.parse(columns)(cells).toEither.left.map(e => String.valueOf(e.getMessage))
                  checked <- validate(read)
                } yield checked
                parsed.left.map(reason => s"line $number: $reason").toValidatedNel
              }
              data.zipWithIndex
                .filter { case (line, _) => line.trim.nonEmpty }
                .traverse { case (line, index) => row(line, index + 2) }
                .toEither
                .left
                .map(_.toList.mkString("; "))
          }
        }
  }

  /** Both rules are checked, so a line that breaks both reports both. */
  private def validate(row: OverrideRow): Either[String, OverrideRow] =
    (
      if (row.rawName.trim.isEmpty) "missing rawName".invalidNel else row.rawName.validNel,
      if (row.rxcui.trim.isEmpty) "missing rxcui".invalidNel
      else if (!row.rxcui.trim.forall(_.isDigit)) s"bad rxcui: ${row.rxcui}".invalidNel
      else row.rxcui.validNel
    ).mapN((_, _) => row).toEither.left.map(_.toList.mkString("; "))
}
