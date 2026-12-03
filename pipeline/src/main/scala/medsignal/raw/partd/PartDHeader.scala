package medsignal.raw.partd

import scala.util.matching.Regex

import cats.syntax.all._

/** Where the two counts of one year are in a line (0-based cell positions). */
final case class YearColumns(year: Int, claims: Int, beneficiaries: Int)

/** The columns this task reads, found by name in the header of one file.
  *
  * The file is wide: a block of columns per year, with the year at the end of each column name, so the
  * positions and the years differ from release to release. `fieldCount` is the number of columns in the
  * header; every data line must have as many.
  */
final case class PartDHeader(
    generic: Int,
    brand: Int,
    manufacturer: Int,
    years: Seq[YearColumns],
    fieldCount: Int
) {

  /** The newest year in the file, which identifies the release. */
  def latestYear: Int = years.map(_.year).max
}

object PartDHeader {

  val GenericColumn: String = "Gnrc_Name"
  val BrandColumn: String = "Brnd_Name"
  val ManufacturerColumn: String = "Mftr_Name"

  private val Claims: Regex = """(?i)Tot_Clms_(\d{4})""".r
  private val Beneficiaries: Regex = """(?i)Tot_Benes_(\d{4})""".r

  /** A byte order mark at the start of the file is not part of the first column name. */
  private val ByteOrderMark: String = 0xfeff.toChar.toString

  /** Reads a header line. Column names are matched without regard to case. */
  def parse(header: String): Either[String, PartDHeader] =
    PartDLineParser
      .splitter()(header.stripPrefix(ByteOrderMark))
      .left
      .map(message => s"unreadable header: $message")
      .flatMap(fromNames)

  def fromNames(names: Seq[String]): Either[String, PartDHeader] = {
    val indexed = names.map(_.trim).zipWithIndex

    def column(name: String): Either[String, Int] =
      indexed.collectFirst { case (n, i) if n.equalsIgnoreCase(name) => i }.toRight(s"missing column $name")

    def byYear(pattern: Regex): Map[Int, Int] =
      indexed.collect { case (pattern(year), i) => year.toInt -> i }.toMap

    val claims = byYear(Claims)
    val beneficiaries = byYear(Beneficiaries)
    val claimYears = claims.keys.toList.sorted

    def block(year: Int): Either[String, YearColumns] =
      beneficiaries
        .get(year)
        .map(YearColumns(year, claims(year), _))
        .toRight(s"Tot_Clms_$year has no Tot_Benes_$year column")

    for {
      generic <- column(GenericColumn)
      brand <- column(BrandColumn)
      manufacturer <- column(ManufacturerColumn)
      _ <- Either.cond(claimYears.nonEmpty, (), "no year block: no column named Tot_Clms_<yyyy>")
      years <- claimYears.traverse(block)
    } yield PartDHeader(generic, brand, manufacturer, years, names.length)
  }
}
