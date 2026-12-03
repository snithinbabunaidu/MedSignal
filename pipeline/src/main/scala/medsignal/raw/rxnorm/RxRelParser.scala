package medsignal.raw.rxnorm

import com.phasmidsoftware.tableparser.core.parse.{CellParser, CellParsers}

/** The three fields of a relationship line that this package uses. Internal to the package.
  *
  * The line reads "`rxcui2` `rela` `rxcui1`": the second concept is the subject. Both identifiers are empty
  * on a line that relates two names rather than two concepts.
  */
final case class RxRel(rxcui1: String, rxcui2: String, rela: String)

/** Reads a line of `RXNREL.RRF` with TableParser. Pure: no Spark, no files. */
object RxRelParser extends CellParsers {

  /** The 16 columns of the file, in order, as the RxNorm technical documentation names them. */
  val Columns: Seq[String] = Seq(
    "RXCUI1",
    "RXAUI1",
    "STYPE1",
    "REL",
    "RXCUI2",
    "RXAUI2",
    "STYPE2",
    "RELA",
    "RUI",
    "SRUI",
    "SAB",
    "SL",
    "DIR",
    "RG",
    "SUPPRESS",
    "CVF"
  )

  implicit val relParser: CellParser[RxRel] = cellParser3(RxRel.apply _)

  /** A new parser. Spark code builds one per partition, on the executor. Only the field count can fail: an
    * empty identifier is legal in this file.
    */
  def parser(): String => Either[String, RxRel] = RrfFormat.parser[RxRel](Columns)

  private lazy val shared: String => Either[String, RxRel] = parser()

  def parse(line: String): Either[String, RxRel] = shared(line)
}
