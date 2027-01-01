package medsignal.api.recall

import java.time.LocalDate

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.Codec
import medsignal.api.{Respond, RouteGroup}
import medsignal.api.reports.CsvOut
import medsignal.api.site.{Notice, WatchRoutes}
import org.http4s.{Charset, HttpRoutes, MediaType, Response, Status}
import org.http4s.dsl.io.*
import org.http4s.headers.{`Content-Disposition`, `Content-Type`}
import org.typelevel.ci.*

/** An NDC read from a recall: `code` is digits only, `found` is as the recall wrote it. */
final case class ExportNdc(kind: String, code: String, found: String) derives Codec.AsObject

/** One recall for an inventory system. Empty `ndcs` or `lots` mean that none could be read, not that the
  * recall has none: the texts are there to be searched.
  */
final case class ExportRecall(
    recallNumber: String,
    classification: String,
    status: String,
    reportDate: LocalDate,
    firm: Option[String],
    reason: Option[String],
    rxcui: Option[String],
    ndcs: List[ExportNdc],
    lots: List[String],
    allLots: Boolean,
    lotRange: Boolean,
    productText: Option[String],
    codeText: Option[String],
    sourceUrl: Option[String]
) derives Codec.AsObject

object ExportRecall:

  /** `codes` are the recall's rows of `recall_code`; a `lot` row carries the lot as its code. */
  def of(n: Notice, codes: List[ExportNdc]): ExportRecall =
    val (lots, ndcs) = codes.partition(_.kind == "lot")
    ExportRecall(
      n.recallNumber,
      n.classification,
      n.status,
      n.reportDate,
      n.firm,
      n.reason,
      n.rxcui,
      ndcs,
      lots.map(_.code),
      n.allLots,
      n.lotRange,
      n.productText,
      n.codeText,
      n.sourceUrl
    )

final case class RecallExport(
    note: String,
    latestReportDate: Option[LocalDate],
    recalls: List[ExportRecall]
) derives Codec.AsObject

/** `GET /api/export/recalls`: the published recalls with what was read from them, as JSON or, with
  * `format=csv`, as CSV. Open recalls by default, all of them with `status=all`. It needs no stock: the
  * matching is done by the system that holds it.
  */
object RecallExportRoutes extends RouteGroup:

  val Note: String =
    "openFDA drug enforcement reports, published weekly. ndcs and lots are read from the recall's own text " +
      "and can be incomplete: also search productText and codeText, and treat a recall with none as one to " +
      "check by hand. Lots are not tied to a particular NDC."

  private val Columns = List(
    "recall_number",
    "classification",
    "status",
    "report_date",
    "firm",
    "reason",
    "rxcui",
    "ndc11",
    "ndc9",
    "ndc10",
    "lots",
    "all_lots",
    "lot_range",
    "product_text",
    "code_text",
    "source_url"
  )

  private final case class Code(recallNumber: String, kind: String, code: String, found: String)

  private def recalls(all: Boolean): ConnectionIO[List[ExportRecall]] =
    val which = if all then Fragment.empty else fr"WHERE" ++ WatchRoutes.Open
    val codes =
      fr"""SELECT recall_number, kind, code, found FROM recall_code
           WHERE recall_number IN (SELECT recall_number FROM recall_notice""" ++ which ++
        fr") ORDER BY recall_number, field, found_at, code"
    (
      (WatchRoutes.NoticeColumns ++ which ++ fr"ORDER BY report_date DESC, recall_number")
        .query[Notice]
        .to[List],
      codes.query[Code].to[List]
    ).mapN { (notices, found) =>
      val byRecall = found.groupBy(_.recallNumber)
      notices.map(n =>
        ExportRecall.of(
          n,
          byRecall.getOrElse(n.recallNumber, Nil).map(c => ExportNdc(c.kind, c.code, c.found))
        )
      )
    }

  /** 11 digits as 5-4-2 and 9 as 5-4, so that a spreadsheet keeps the leading zeros. */
  private def dashed(ndc: ExportNdc): String = ndc.kind match
    case "ndc11" => s"${ndc.code.take(5)}-${ndc.code.slice(5, 9)}-${ndc.code.drop(9)}"
    case "ndc9"  => s"${ndc.code.take(5)}-${ndc.code.drop(5)}"
    case _       => ndc.code

  /** Feed text that a spreadsheet would run as a formula is made plain text. */
  private def field(text: String): String =
    val value = CsvOut.safe(text)
    if value.exists(",\"\r\n".contains(_)) then "\"" + value.replace("\"", "\"\"") + "\"" else value

  def csv(rows: List[ExportRecall]): String =
    val lines = rows.map { r =>
      def ndcs(kind: String) = r.ndcs.filter(_.kind == kind).map(dashed).mkString(";")
      List(
        r.recallNumber,
        r.classification,
        r.status,
        r.reportDate.toString,
        r.firm.getOrElse(""),
        r.reason.getOrElse(""),
        r.rxcui.getOrElse(""),
        ndcs("ndc11"),
        ndcs("ndc9"),
        ndcs("ndc10"),
        r.lots.mkString(";"),
        r.allLots.toString,
        r.lotRange.toString,
        r.productText.getOrElse(""),
        r.codeText.getOrElse(""),
        r.sourceUrl.getOrElse("")
      )
    }
    (Columns :: lines).map(_.map(field).mkString("", ",", "\r\n")).mkString

  private def csvFile(name: String, rows: List[ExportRecall]): Response[IO] =
    Response[IO](Status.Ok)
      .withEntity(csv(rows))
      .withContentType(`Content-Type`(MediaType.text.csv, Charset.`UTF-8`))
      .putHeaders(`Content-Disposition`("attachment", Map(ci"filename" -> name)))

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case request @ GET -> Root / "api" / "export" / "recalls" =>
      val status = request.params.getOrElse("status", "open")
      val format = request.params.getOrElse("format", "json")
      if !Set("open", "all")(status) then Respond.error(Status.BadRequest, "status must be open or all")
      else if !Set("json", "csv")(format) then Respond.error(Status.BadRequest, "format must be json or csv")
      else
        Respond.published(xa, "recall_notice", "recall_code")(
          recalls(status == "all").map { rows =>
            if format == "csv" then IO.pure(csvFile(s"recalls-$status.csv", rows))
            else Respond.json(Status.Ok, RecallExport(Note, rows.map(_.reportDate).maxOption, rows))
          }
        )
  }
