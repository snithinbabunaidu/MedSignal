package medsignal.api.shortages

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter

import scala.util.Try

import io.circe.Json
import io.circe.parser.parse

/** One record of openFDA's drug shortages. `ndc` is as written; `ndc9` is the labeler and product. */
final case class ShortageRecord(
    genericName: String,
    company: Option[String],
    presentation: Option[String],
    ndc: Option[String],
    status: String,
    availability: Option[String],
    reason: Option[String],
    dosageForm: Option[String],
    relatedInfo: Option[String],
    initialDate: Option[LocalDate],
    updateDate: Option[LocalDate],
    discontinuedDate: Option[LocalDate]
):
  def ndc9: Option[String] = ndc.flatMap(Ndc.nine)

  /** The same for the same line of the list from one load to the next; its status may change. */
  def id: String =
    val text = List(ndc, Some(genericName), company, presentation).map(_.getOrElse("")).mkString("\u001f")
    MessageDigest
      .getInstance("SHA-256")
      .digest(text.getBytes(StandardCharsets.UTF_8))
      .take(16)
      .map(b => f"$b%02x")
      .mkString

/** One page: its records as sent, how many there are in all, and when openFDA last updated them. */
final case class ShortagePage(records: List[Json], total: Int, updated: Option[String])

/** Reads the answers of `/drug/shortages.json`. Pure. */
object ShortageFeed:

  val Current = "Current"
  val Discontinuing = "To Be Discontinued"
  val Resolved = "Resolved"

  private val Dates = DateTimeFormatter.ofPattern("MM/dd/yyyy")

  def page(body: String): Either[String, ShortagePage] =
    parse(body).left
      .map(_ => "the answer is not JSON")
      .flatMap { json =>
        val meta = json.hcursor.downField("meta")
        val page = for
          records <- json.hcursor.get[List[Json]]("results")
          total <- meta.downField("results").get[Int]("total")
        yield ShortagePage(records, total, meta.get[String]("last_updated").toOption)
        page.left.map(_ => "the answer has no results or no total")
      }

  def record(json: Json): Option[ShortageRecord] =
    val c = json.hcursor
    def text(field: String) = c.get[String](field).toOption.map(_.trim).filter(_.nonEmpty)
    def date(field: String) = text(field).flatMap(d => Try(LocalDate.parse(d, Dates)).toOption)
    for
      name <- text("generic_name")
      status <- text("status")
    yield ShortageRecord(
      name,
      text("company_name"),
      text("presentation"),
      text("package_ndc"),
      status,
      text("availability"),
      text("shortage_reason"),
      text("dosage_form"),
      text("related_info"),
      date("initial_posting_date"),
      date("update_date"),
      date("discontinued_date")
    )

  /** One record for each id. openFDA repeats some lines: a current shortage wins over a discontinuation or a
    * resolved one, then the later update.
    */
  def merge(records: List[ShortageRecord]): List[ShortageRecord] =
    def rank(r: ShortageRecord) =
      (
        List(Current, Discontinuing).indexOf(r.status) match
          case -1 => 2
          case n  => n
        ,
        -r.updateDate.fold(0L)(_.toEpochDay)
      )
    records.groupBy(_.id).values.map(_.minBy(rank)).toList.sortBy(r => (r.genericName, r.id))
