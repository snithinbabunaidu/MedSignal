package medsignal.api.purchases

import java.time.LocalDate

import scala.util.Try

import io.circe.Codec
import medsignal.api.site.{Csv, LineError, SiteLists}

/** One line of a purchase file as it was understood. `ndc` is 11 digits. */
final case class PurchaseRow(
    line: Int,
    ndc: Option[String],
    name: Option[String],
    lot: Option[String],
    purchasedOn: Option[LocalDate],
    quantity: Option[BigDecimal],
    supplier: Option[String],
    invoice: Option[String]
) derives Codec.AsObject

/** Which column of the file was read as which field. */
final case class Mapped(field: String, column: String) derives Codec.AsObject

/** What was read from a file. It can be stored only when `errorCount` is 0. */
final case class ReadFile(
    mapping: List[Mapped],
    ignored: List[String],
    rows: Vector[PurchaseRow],
    errors: List[LineError],
    errorCount: Int
)

/** Reading a wholesaler's CSV. Columns are found by their usual names, others are ignored and named back, and
  * a file with a patient column is refused. A value that cannot be read for certain is refused with its line:
  * nothing is guessed. Pure.
  */
object PurchaseFile:

  /** How many refused lines are reported. */
  val MaxErrors: Int = 50
  val MaxRows: Int = 200000

  /** Each field with the column names it is known by, the preferred first. Compared without case, spaces or
    * punctuation.
    */
  val Aliases: List[(String, List[String])] = List(
    "ndc" -> List(
      "ndc",
      "ndcnumber",
      "ndcno",
      "ndcnum",
      "itemndc",
      "productndc",
      "drugndc",
      "ndccode",
      "ndc11",
      "nationaldrugcode"
    ),
    "name" -> List(
      "description",
      "itemdescription",
      "productdescription",
      "drugdescription",
      "productname",
      "itemname",
      "drugname",
      "product",
      "name",
      "drug"
    ),
    "lot" -> List("lot", "lotnumber", "lotno", "lotnum", "lotid"),
    "date" -> List(
      "invoicedate",
      "purchasedate",
      "datepurchased",
      "transactiondate",
      "shipdate",
      "shippeddate",
      "orderdate",
      "date"
    ),
    "quantity" -> List("quantity", "qty", "quantityshipped", "qtyshipped", "shippedqty", "quantityordered"),
    "supplier" -> List(
      "supplier",
      "wholesaler",
      "vendor",
      "suppliername",
      "wholesalername",
      "vendorname",
      "distributor"
    ),
    "invoice" -> List("invoicenumber", "invoiceno", "invoicenum", "invoice")
  )

  private val PatientParts = List(
    "patient",
    "prescriber",
    "prescribing",
    "physician",
    "dateofbirth",
    "birthdate",
    "socialsecurity",
    "medicalrecord",
    "diagnosis",
    "insurance",
    "memberid",
    "rxnumber"
  )
  private val PatientWords = Set("mrn", "dob", "ssn", "icd", "icd10", "birth", "gender", "sex")

  private def compact(header: String): String = header.toLowerCase.filter(_.isLetterOrDigit)

  def looksLikePatientData(header: String): Boolean =
    val words = header.toLowerCase.split("[^a-z0-9]+").toSet
    PatientParts.exists(compact(header).contains) || words.exists(PatientWords)

  private val Scientific = "(?i)[0-9]+(\\.[0-9]+)?E\\+?[0-9]+"
  private val Formula = "=\"(.*)\"".r

  /** Excel writes `="0012"` to keep zeros; the text inside is what was meant. */
  private def plain(cell: String): String = cell.trim match
    case Formula(inner) => inner.trim
    case other          => other

  def ndc(text: String): Either[String, String] =
    if text.matches(Scientific) then
      Left(s"NDC '$text' was turned into a number by a spreadsheet: export the column as text")
    else if text.matches("\\d{1,9}") then
      Left(s"NDC '$text' is too short, a spreadsheet may have dropped zeros: export the column as text")
    else if text.matches("\\d+\\.0+") then
      Left(s"NDC '$text' was turned into a number by a spreadsheet: export the column as text")
    else SiteLists.ndc(text)

  private val Iso = "(\\d{4})-(\\d{1,2})-(\\d{1,2})".r
  private val Us = "(\\d{1,2})/(\\d{1,2})/(\\d{4}|\\d{2})".r
  private val Time = "(?i)[ T]\\d{1,2}:\\d{2}(:\\d{2}(\\.\\d+)?)?( ?[AP]M)?Z?$"

  /** `yyyy-mm-dd`, or month/day/year as United States wholesalers write it. */
  def date(text: String, today: LocalDate): Either[String, LocalDate] =
    val day = text.replaceFirst(Time, "").trim
    val parsed = day match
      case Iso(y, m, d) => Try(LocalDate.of(y.toInt, m.toInt, d.toInt)).toOption
      case Us(m, d, y)  =>
        val year = if y.length == 2 then 2000 + y.toInt else y.toInt
        Try(LocalDate.of(year, m.toInt, d.toInt)).toOption
      case _ => None
    parsed match
      case None                        => Left(s"'$text' is not a date: use yyyy-mm-dd or month/day/year")
      case Some(d) if d.getYear < 2000 => Left(s"date '$text' is before 2000")
      case Some(d) if d.isAfter(today.plusDays(1)) => Left(s"date '$text' is in the future")
      case Some(d)                                 => Right(d)

  private def quantity(text: String): Either[String, BigDecimal] =
    val number = text.replaceAll(",(?=\\d{3}(\\D|$))", "")
    if number.matches("-?\\d{1,9}(\\.\\d{1,3})?") then Right(BigDecimal(number))
    else Left(s"'$text' is not a quantity")

  private def lot(text: String): Either[String, String] =
    if text.matches("(?i)[0-9]+(\\.[0-9]+)?E\\+[0-9]+") then
      Left(s"lot '$text' was turned into a number by a spreadsheet: export the column as text")
    else Right(text)

  private def refused(reason: String): ReadFile =
    ReadFile(Nil, Nil, Vector.empty, List(LineError(1, reason)), 1)

  def read(text: String, today: LocalDate): ReadFile =
    if text.startsWith("PK") then refused("this is an Excel file: save it as CSV and choose that file")
    else
      Csv.parse(text) match
        case Left(reason)                                 => refused(reason)
        case Right(records) if records.size < 2           => refused("the file has no lines under its header")
        case Right(records) if records.size - 1 > MaxRows =>
          refused(s"the file has more than $MaxRows lines: export a shorter period")
        case Right(records) => table(records.head.cells.map(_.trim), records.tail, today)

  private def table(header: Vector[String], records: Vector[Csv.Record], today: LocalDate): ReadFile =
    val patient = header.filter(looksLikePatientData)
    val found: List[(String, Int)] = Aliases.flatMap { (field, names) =>
      names.view.map(n => header.indexWhere(compact(_) == n)).find(_ >= 0).map(field -> _)
    }
    val known = Aliases.flatMap(_._2).toSet
    val repeated =
      header.map(compact).filter(known).groupBy(identity).collect { case (n, all) if all.size > 1 => n }
    val column = found.toMap
    if patient.nonEmpty then
      refused(
        s"column(s) ${patient.map(c => s"'$c'").mkString(", ")} look like patient data: remove them and export again. Nothing was kept"
      )
    else if !column.contains("ndc") then
      val hint =
        if header.size == 1 && (header.head.contains('\t') || header.head.contains(';')) then
          ". The file is not separated by commas: save it as CSV"
        else ". The first line of the file must name the columns"
      refused(s"no NDC column was found (NDC, NDC Number or Item NDC)$hint")
    else if repeated.nonEmpty then refused(s"a column is named twice: ${repeated.mkString(", ")}")
    else
      val used = found.map(_._2).toSet
      val results = records.map(r => row(r, header.size, column, today))
      val errors = results.collect { case Left(e) => e }
      ReadFile(
        found.map((field, at) => Mapped(field, header(at))),
        header.zipWithIndex.collect { case (name, at) if !used(at) && name.nonEmpty => name }.toList,
        results.collect { case Right(r) => r },
        errors.take(MaxErrors).toList,
        errors.size
      )

  private def row(
      record: Csv.Record,
      width: Int,
      column: Map[String, Int],
      today: LocalDate
  ): Either[LineError, PurchaseRow] =
    val cells = record.cells
    def cell(field: String): Option[String] =
      column.get(field).flatMap(cells.lift).map(plain).filter(_.nonEmpty)
    def optional[A](field: String)(read: String => Either[String, A]): Either[String, Option[A]] =
      cell(field).fold(Right(None))(read(_).map(Some(_)))
    val result =
      if cells.size < width || cells.drop(width).exists(_.trim.nonEmpty) then
        Left(s"${cells.size} fields, the header has $width")
      else
        for
          code <- optional("ndc")(ndc)
          _ <- Either.cond(code.isDefined || cell("name").isDefined, (), "no NDC and no description")
          lotRead <- optional("lot")(lot)
          day <- optional("date")(date(_, today))
          count <- optional("quantity")(quantity)
        yield PurchaseRow(
          record.line,
          code,
          cell("name"),
          lotRead,
          day,
          count,
          cell("supplier"),
          cell("invoice")
        )
    result.left.map(LineError(record.line, _))
