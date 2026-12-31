package medsignal.api.site

import scala.util.Try

import io.circe.Codec

/** One line of a site's formulary. `rxcui` is filled from the drug table when the name is one it holds. */
final case class FormularyRow(line: Int, name: Option[String], ndc: Option[String], rxcui: Option[String])
    derives Codec.AsObject

/** Why one line was refused. */
final case class LineError(line: Int, reason: String) derives Codec.AsObject

/** Reading a site's formulary. A file is taken whole or not at all: a line left out would be a drug nobody
  * watches. Only the named columns are accepted, so that a file with patient columns is refused. Pure.
  */
object SiteLists:

  val FormularyColumns: List[String] = List("name", "ndc", "rxcui")

  /** How many refused lines are reported. */
  val MaxErrors: Int = 50

  private val Dashed = "(\\d{4,5})-(\\d{3,4})-(\\d{1,2})".r

  /** An NDC as 11 digits. The 10-digit forms are read only with their dashes, which say where the missing
    * zero goes.
    */
  def ndc(text: String): Either[String, String] =
    def pad(s: String, width: Int) = "0" * (width - s.length) + s
    text.trim match
      case Dashed(a, b, c)
          if Set((4, 4, 2), (5, 3, 2), (5, 4, 1), (5, 4, 2))((a.length, b.length, c.length)) =>
        Right(pad(a, 5) + pad(b, 4) + pad(c, 2))
      case s if s.matches("\\d{11}") => Right(s)
      case s if s.matches("\\d{10}") =>
        Left(s"NDC '$s' has 10 digits and no dashes: write it with dashes, or with 11 digits")
      case s => Left(s"'$s' is not an NDC")

  private type Cells = String => Option[String]

  /** Checks the header, then reads every line, keeping the first `MaxErrors` refusals. */
  private def read[A](text: String, allowed: List[String], required: List[String])(
      row: (Int, Cells) => Either[String, A]
  ): Either[List[LineError], Vector[A]] =
    def header(line: Int, reason: String) = Left(List(LineError(line, reason)))
    Csv.parse(text) match
      case Left(reason)                       => header(1, reason)
      case Right(records) if records.size < 2 => header(1, "the file has no lines under its header")
      case Right(records)                     =>
        val names = records.head.cells.map(_.trim.toLowerCase)
        val unknown = names.filterNot(allowed.contains)
        val missing = required.filterNot(names.contains)
        if unknown.nonEmpty then
          header(
            records.head.line,
            s"unknown column(s) ${unknown.map(n => s"'$n'").mkString(", ")}: only ${allowed.mkString(", ")} " +
              "are accepted, and patient data must not be uploaded"
          )
        else if missing.nonEmpty then
          header(records.head.line, s"missing column(s) ${missing.mkString(", ")}")
        else if names.distinct.size != names.size then header(records.head.line, "a column is named twice")
        else
          val rows = records.tail.map { record =>
            val result =
              if record.cells.size != names.size then
                Left(s"${record.cells.size} fields, the header has ${names.size}")
              else
                val cells = names.zip(record.cells.map(_.trim)).toMap
                row(record.line, name => cells.get(name).filter(_.nonEmpty))
            result.left.map(LineError(record.line, _))
          }
          val errors = rows.collect { case Left(e) => e }
          if errors.nonEmpty then Left(errors.take(MaxErrors).toList)
          else Right(rows.collect { case Right(r) => r })

  def formulary(text: String): Either[List[LineError], Vector[FormularyRow]] =
    read(text, FormularyColumns, Nil) { (line, cell) =>
      for
        code <- cell("ndc").fold(Right(None))(ndc(_).map(Some(_)))
        _ <- Either.cond(
          code.isDefined || cell("name").isDefined || cell("rxcui").isDefined,
          (),
          "none of name, ndc or rxcui"
        )
      yield FormularyRow(line, cell("name"), code, cell("rxcui"))
    }
