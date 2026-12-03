package medsignal.spike.tableparser

import scala.util.{Failure, Success, Try}
import scala.util.matching.Regex

import com.phasmidsoftware.tableparser.core.parse.{
  CellParser,
  CellParsers,
  DefaultRowConfig,
  LineParser,
  StandardStringsParser
}
import com.phasmidsoftware.tableparser.core.table.Header

/** Builds a FAERS DRUG line parser from a header line, with TableParser 1.7.2.
  *
  * Two TableParser pieces are used: `LineParser` splits a line into cells, and a `CellParser[DrugRow]`
  * (through `StandardStringsParser`) turns the cells into a `DrugRow`, finding each column by its header
  * name. Between the two, the number of cells is checked against the header, because the six columns read
  * here are the first six and a truncated line would otherwise still parse.
  */
object TableParserDrugParser extends CellParsers {

  /** FAERS lines are `$`-delimited with no quoting. TableParser always tries a quoted cell and a list cell
    * before a plain one, so the quote, list separator and list brackets are set to control characters that do
    * not occur in the files. A double quote is then an ordinary character.
    */
  object FaersRowConfig extends DefaultRowConfig {
    override val delimiter: Regex = """\$""".r
    override val string: Regex = """[^$]*""".r
    override val quote: Char = '\u0000'
    override val listSep: Char = '\u0001'
    override val listEnclosure: String = "\u0002\u0003"
  }

  /** An empty cell is `None`. */
  implicit val optionalText: CellParser[Option[String]] = cellParserOptionNonEmptyString

  implicit val drugRowParser: CellParser[DrugRow] = cellParser6(DrugRow.apply _)

  /** The parser for one file. Build it where it is used: it holds a `LineParser`, which is not serializable,
    * so it cannot be built on the driver and shipped to executors.
    */
  def parser(header: String): String => Try[DrugRow] = {
    val lineParser = LineParser.apply(FaersRowConfig)
    val typed = StandardStringsParser[DrugRow]()
    lineParser.parseRow((trimEnd(header), -1)) match {
      case Failure(e)     => _ => Failure(e)
      case Success(names) =>
        val columns = Header.create(names: _*)
        val expected = names.length
        line =>
          for {
            cells <- lineParser.parseRow((trimEnd(line), 0))
            _ <-
              if (cells.length == expected) Success(())
              else Failure(new IllegalArgumentException(s"expected $expected fields, found ${cells.length}"))
            row <- typed.parse(columns)(cells)
          } yield row
    }
  }

  /** FAERS files end lines with CR LF. Spark removes both; other readers may leave the CR. */
  private def trimEnd(line: String): String = line.stripSuffix("\r")
}
