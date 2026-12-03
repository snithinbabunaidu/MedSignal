package medsignal.raw.rxnorm

import cats.data.ValidatedNel
import cats.syntax.all._
import com.phasmidsoftware.tableparser.core.parse.{CellParser, CellParsers, ColumnHelper}

/** Reads a line of `RXNCONSO.RRF` with TableParser. Pure: no Spark, no files. */
object RxConsoParser extends CellParsers {

  /** The 18 columns of the file, in order, as the RxNorm technical documentation names them. */
  val Columns: Seq[String] = Seq(
    "RXCUI",
    "LAT",
    "TS",
    "LUI",
    "STT",
    "SUI",
    "ISPREF",
    "RXAUI",
    "SAUI",
    "SCUI",
    "SDUI",
    "SAB",
    "TTY",
    "CODE",
    "STR",
    "SRL",
    "SUPPRESS",
    "CVF"
  )

  /** `rxcui`, `tty` and `sab` are found by their own names; the field `name` is the column `STR`. */
  implicit val columnNames: ColumnHelper[RxNormName] = columnHelper("name" -> "STR")

  implicit val nameParser: CellParser[RxNormName] = cellParser4(RxNormName.apply _)

  /** A new parser. Spark code builds one per partition, on the executor. A failure carries every reason,
    * joined with "; ".
    */
  def parser(): String => Either[String, RxNormName] = {
    val row = RrfFormat.parser[RxNormName](Columns)
    line => row(line).flatMap(validate)
  }

  /** The three required fields are checked independently, so a line missing two of them reports both. The
    * name is kept exactly as written.
    */
  def validate(name: RxNormName): Either[String, RxNormName] =
    (required("RXCUI", name.rxcui), required("TTY", name.tty), required("STR", name.name))
      .mapN((_, _, _) => name)
      .toEither
      .left
      .map(_.toList.mkString("; "))

  private lazy val shared: String => Either[String, RxNormName] = parser()

  def parse(line: String): Either[String, RxNormName] = shared(line)

  private def required(column: String, value: String): ValidatedNel[String, String] =
    if (value.trim.isEmpty) s"missing $column".invalidNel else value.validNel
}
