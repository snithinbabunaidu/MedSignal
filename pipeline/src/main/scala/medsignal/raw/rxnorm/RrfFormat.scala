package medsignal.raw.rxnorm

import scala.util.matching.Regex

import com.phasmidsoftware.tableparser.core.parse.{
  CellParser,
  DefaultRowConfig,
  LineParser,
  StandardStringsParser
}
import com.phasmidsoftware.tableparser.core.table.Header

/** The layout the RxNorm release files share: `|` between fields, no header line, no quoting, and one more
  * `|` after the last field.
  */
object RrfFormat {

  /** TableParser always tries a quoted cell and a list cell before a plain one. The files have neither, and
    * names contain double quotes, braces and commas, so the quote, list separator and list brackets are set
    * to control characters that do not occur. A double quote is then an ordinary character.
    */
  object RowConfig extends DefaultRowConfig {
    override val delimiter: Regex = """\|""".r
    override val string: Regex = """[^|]*""".r
    override val quote: Char = '\u0000'
    override val listSep: Char = '\u0001'
    override val listEnclosure: String = "\u0002\u0003"
  }

  /** A parser for one file whose columns are `columns`, in that order.
    *
    * The files have no header line, so the header TableParser needs is built here from the documented column
    * names. `LineParser` splits a line into cells, the number of cells is checked, and the `CellParser[T]`
    * builds the row, finding each column by name.
    *
    * Build it where it is used: it holds a `LineParser`, which is not serializable.
    */
  def parser[T: CellParser](columns: Seq[String]): String => Either[String, T] = {
    val lineParser = LineParser.apply(RowConfig)
    val typed = StandardStringsParser[T]()
    val header = Header.create(columns: _*)
    val expected = columns.length
    line =>
      for {
        cells <- lineParser.parseRow((withoutEnd(line), 0)).toEither.left.map(message)
        _ <- Either.cond(cells.length == expected, (), s"expected $expected fields, found ${cells.length}")
        row <- typed.parse(header)(cells).toEither.left.map(message)
      } yield row
  }

  /** Removes a line ending left by a reader that splits on LF only, then the one `|` that ends every line.
    * Without this the closing `|` would count as one more, empty, field.
    */
  def withoutEnd(line: String): String = line.stripSuffix("\r").stripSuffix("|")

  private def message(e: Throwable): String = Option(e.getMessage).getOrElse(e.getClass.getName)
}
