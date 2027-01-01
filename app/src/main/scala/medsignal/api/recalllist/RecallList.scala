package medsignal.api.recalllist

import java.time.LocalDate

import io.circe.Codec
import medsignal.api.impact.Answer

/** One recall of the list. `answer` is empty when the recall is not on the site's list: that says nothing
  * about whether it concerns the site.
  */
final case class RecallItem(
    recallNumber: String,
    classification: String,
    status: String,
    firm: Option[String],
    product: Option[String],
    reason: Option[String],
    reportDate: LocalDate,
    sourceUrl: Option[String],
    answer: Option[Answer],
    why: String,
    caseState: String // none, open, closed
) derives Codec.AsObject

/** How many of the recalls that pass the search and class are the site's, and how many there are at all. */
final case class RecallCounts(affected: Int, cannotTell: Int, all: Int) derives Codec.AsObject

final case class RecallPage(
    total: Int,
    page: Int,
    size: Int,
    counts: RecallCounts,
    items: List[RecallItem]
) derives Codec.AsObject

/** What was asked for. */
final case class RecallQuery(
    classification: Option[String],
    q: Option[String],
    openOnly: Boolean,
    page: Int,
    size: Int
):
  def offset: Long = (page - 1).toLong * size

/** The rules of the recall list. Pure. */
object RecallListRules:

  val DefaultSize = 50
  val MaxSize = 100
  val MaxSearch = 100

  /** Reads the address parameters; a value that means nothing is refused rather than ignored. */
  def query(params: Map[String, String]): Either[String, RecallQuery] =
    def param(name: String) = params.get(name).map(_.trim).filter(_.nonEmpty)
    def oneOf(name: String, values: List[String]): Either[String, Option[String]] =
      param(name) match
        case Some(v) if !values.contains(v) => Left(s"$name must be ${values.mkString(" or ")}")
        case other                          => Right(other)
    def number(name: String, otherwise: Int): Either[String, Int] =
      param(name).fold(Right(otherwise))(_.toIntOption.toRight(s"$name must be a whole number"))
    for
      // the site's own list is GET /api/impact
      _ <- oneOf("view", List("all"))
      status <- oneOf("status", List("open", "all"))
      page <- number("page", 1)
      size <- number("size", DefaultSize)
    yield RecallQuery(
      param("class"),
      param("q").map(_.take(MaxSearch)),
      !status.contains("all"),
      page.max(1),
      size.max(1).min(MaxSize)
    )

  /** The 9 or 11 digits an NDC typed with or without dashes stands for. */
  def ndcForms(text: String): List[String] =
    if !text.matches("[0-9][0-9 -]{6,14}") then Nil
    else
      val segments = text.split("[ -]+").toList
      def pad(s: String, n: Int) = "0" * (n - s.length) + s
      val padded = segments match
        case List(a, b) if a.length <= 5 && b.length <= 4                     => Some(pad(a, 5) + pad(b, 4))
        case List(a, b, c) if a.length <= 5 && b.length <= 4 && c.length <= 2 =>
          Some(pad(a, 5) + pad(b, 4) + pad(c, 2))
        case _ => None
      (segments.mkString :: padded.toList).distinct
