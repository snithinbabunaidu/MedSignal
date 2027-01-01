package medsignal.api.feed

import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.LocalDate
import java.time.format.{DateTimeFormatter, ResolverStyle}

import scala.util.Try

import io.circe.Decoder

/** One record of openFDA's drug enforcement data, as it arrives. */
final case class RecallRecord(
    recallNumber: Option[String],
    classification: Option[String],
    status: Option[String],
    reason: Option[String],
    productDescription: Option[String],
    firm: Option[String],
    initiationDate: Option[String],
    reportDate: Option[String],
    codeInfo: Option[String],
    moreCodeInfo: Option[String]
)

object RecallRecord:

  given Decoder[RecallRecord] = Decoder.forProduct10(
    "recall_number",
    "classification",
    "status",
    "reason_for_recall",
    "product_description",
    "recalling_firm",
    "recall_initiation_date",
    "report_date",
    "code_info",
    "more_code_info"
  )(RecallRecord.apply)

/** A row of `recall_code`. */
final case class FeedCode(
    kind: String,
    code: String,
    product: Option[String],
    field: String,
    found: String,
    foundAt: Int
)

/** A row of `recall_notice` and its codes. */
final case class FeedRecall(
    number: String,
    rxcui: Option[String],
    classification: String,
    status: String,
    reason: String,
    productText: String,
    codeText: String,
    firm: String,
    reportDate: LocalDate,
    sourceUrl: String,
    ndcs: Int,
    lots: Int,
    allLots: Boolean,
    lotRange: Boolean,
    codes: List[FeedCode]
)

/** Why a record is not stored. */
enum Skipped:
  case NoNumber, Incomplete, BadDate

/** From openFDA records to the rows the pipeline would publish. Pure. */
object FeedRecalls:

  private val Ymd = DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT)

  def date(text: String): Option[LocalDate] = Try(LocalDate.parse(text.trim, Ymd)).toOption

  def sourceUrl(number: String): String =
    "https://api.fda.gov/drug/enforcement.json?search=recall_number:" +
      URLEncoder.encode("\"" + number + "\"", UTF_8)

  /** The codes of one recall's texts, as `recall_code` rows. */
  def codes(product: String, codeInfo: String, moreCodeInfo: String): List[FeedCode] =
    RecallIdentifiers
      .read(product, codeInfo, moreCodeInfo)
      .toList
      .map { i =>
        val ofProduct = Option.when(i.kind == RecallIdentifiers.Ndc11 || i.kind == RecallIdentifiers.Ndc9)(
          i.value.take(9)
        )
        FeedCode(i.kind, i.value, ofProduct, i.field, i.found, i.start)
      }

  /** The same fields must be present as the pipeline requires. The codes are read from the text as published;
    * the stored product text is trimmed.
    */
  def read(r: RecallRecord): Either[Skipped, FeedRecall] =
    r.recallNumber.map(_.trim).filter(_.nonEmpty).toRight(Skipped.NoNumber).flatMap { number =>
      (
        r.classification,
        r.status,
        r.reason,
        r.productDescription,
        r.firm,
        r.initiationDate,
        r.reportDate
      ) match
        case (Some(kind), Some(status), Some(reason), Some(product), Some(firm), Some(_), Some(reported)) =>
          date(reported).toRight(Skipped.BadDate).map { reportDate =>
            val info = r.codeInfo.getOrElse("")
            val more = r.moreCodeInfo.getOrElse("")
            val both = s"$info\n$more"
            val found = codes(product, info, more)
            val ndcs = found.count(_.kind != RecallIdentifiers.Lot)
            FeedRecall(
              number,
              None,
              kind.trim,
              status.trim,
              reason.trim,
              product.trim,
              Seq(info, more).filter(_.trim.nonEmpty).mkString("\n"),
              firm.trim,
              reportDate,
              sourceUrl(number),
              ndcs,
              found.size - ndcs,
              RecallIdentifiers.saysAllLots(both),
              RecallIdentifiers.saysRange(both),
              found
            )
          }
        case _ => Left(Skipped.Incomplete)
    }

  private def rank(status: String): Int = status match
    case "Terminated" => 3
    case "Completed"  => 2
    case "Ongoing"    => 1
    case _            => 0

  /** One per recall number: the newest report date, then the most final status. */
  def latest(recalls: List[FeedRecall]): List[FeedRecall] =
    recalls
      .groupBy(_.number)
      .values
      .map(_.maxBy(r => (r.reportDate.toEpochDay, rank(r.status))))
      .toList
      .sortBy(_.number)
