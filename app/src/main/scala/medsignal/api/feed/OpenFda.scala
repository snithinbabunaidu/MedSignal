package medsignal.api.feed

import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8

import cats.effect.IO
import io.circe.Decoder
import io.circe.parser.parse

/** Searches of openFDA drug enforcement. A search is followed page by page (`search_after`, which has no
  * limit on how far it goes) and must give as many records as openFDA says it has, or it fails.
  */
final class OpenFda(web: Web, apiKey: Option[String]):

  val Base = "https://api.fda.gov/drug/enforcement.json"

  private val PageLimit = 1000

  private final case class Page(total: Long, records: List[RecallRecord])

  private given Decoder[Page] = Decoder.instance { c =>
    for
      total <- c.downField("meta").downField("results").get[Long]("total")
      records <- c.get[List[RecallRecord]]("results")
    yield Page(total, records)
  }

  private def keyed(url: String): String =
    apiKey.fold(url)(k => s"${url.replaceAll("&api_key=[^&]*", "")}&api_key=${URLEncoder.encode(k, UTF_8)}")

  private def fail[A](message: String): IO[A] = IO.raiseError(new RuntimeException(s"openFDA: $message"))

  /** Every record of `search`, or of the whole data set. */
  def all(search: Option[String]): IO[List[RecallRecord]] =
    def pages(url: String, done: Vector[RecallRecord], first: Boolean): IO[List[RecallRecord]] =
      web.get(keyed(url)).flatMap { reply =>
        // openFDA answers 404 when a search matches nothing
        if first && search.isDefined && reply.status == 404 && reply.body.contains("No matches found") then
          IO.pure(Nil)
        else if reply.status != 200 then fail(s"HTTP ${reply.status} after ${done.size} records")
        else
          parse(reply.body).flatMap(_.as[Page]) match
            case Left(_)     => fail(s"an answer that could not be read after ${done.size} records")
            case Right(page) =>
              val got = done ++ page.records
              reply.next match
                case Some(next) if got.size < page.total && page.records.nonEmpty =>
                  if next.startsWith(s"$Base?") then pages(next, got, false)
                  else fail("the next page is not at openFDA")
                case _ if got.size.toLong == page.total => IO.pure(got.toList)
                case _                                  =>
                  fail(s"incomplete answer: ${got.size} of ${page.total} records")
      }
    val query = search.fold("")(s => s"search=$s&")
    pages(s"$Base?${query}sort=report_date:asc&limit=$PageLimit", Vector.empty, true)

object OpenFda:

  val Ongoing: String = "status:%22Ongoing%22"

  /** Report dates in the range, both ends included, as `yyyyMMdd`. */
  def reported(from: String, to: String): String = s"report_date:%5B$from+TO+$to%5D"

  /** Any of these recall numbers. Numbers with other than letters, digits and dashes are left out. */
  def numbered(numbers: List[String]): Option[String] =
    val safe = numbers.filter(_.matches("[A-Za-z0-9-]+"))
    Option.when(safe.nonEmpty)(safe.map(n => s"%22$n%22").mkString("recall_number:(", "+", ")"))
