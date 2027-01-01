package medsignal.raw.reference.communications

import java.net.URI
import java.sql.Date
import java.time.LocalDate
import java.time.format.{DateTimeFormatter, ResolverStyle}

import scala.util.Try

import org.apache.commons.text.StringEscapeUtils

/** One row of the index. */
final case class Listed(url: String, title: String, published: Date)

/** What one page held: the communications, and the rows that could not be read, each with why. */
final case class ReadPage(listed: Vector[Listed], unread: Vector[(String, String)])

/** Reads the index of FDA's Drug Safety Communications: one HTML table with the columns Date and Title, each
  * title a link. Pure. A page without that table is an error, so that a changed page is never taken for an
  * empty list.
  */
object CommunicationPage {

  private val Table = "(?is)<table\\b.*?</table>".r
  private val Row = "(?is)<tr\\b[^>]*>(.*?)</tr>".r
  private val Header = "(?is)<th\\b[^>]*>(.*?)</th>".r
  private val Cell = "(?is)<td\\b[^>]*>(.*?)</td>".r
  private val Link = "(?is)<a\\b[^>]*?\\shref=\"([^\"]+)\"".r
  private val Tag = "(?s)<[^>]*>".r

  private val Dates = List("M-d-uuuu", "M-d-uu", "M/d/uuuu")
    .map(DateTimeFormatter.ofPattern(_).withResolverStyle(ResolverStyle.STRICT))

  /** A cell's text: no tags, entities decoded, runs of white space (and no-break spaces) as one space. */
  private def text(html: String): String =
    StringEscapeUtils
      .unescapeHtml4(Tag.replaceAllIn(html, ""))
      .replaceAll("[\\s\\u00a0]+", " ")
      .trim

  private def date(s: String): Option[Date] =
    Dates.view.flatMap(f => Try(LocalDate.parse(s, f)).toOption).headOption.map(Date.valueOf)

  private def row(cells: List[String], base: URI): Either[String, Listed] =
    cells match {
      case day :: title :: Nil =>
        for {
          published <- date(text(day)).toRight(s"'${text(day)}' is not a date")
          href <- Link.findFirstMatchIn(title).map(_.group(1)).toRight("no link")
          url <- Try(base.resolve(StringEscapeUtils.unescapeHtml4(href.trim))).toOption
            .filter(u => u.getScheme == "https" && u.getHost == base.getHost)
            .toRight(s"the link '$href' does not lead to ${base.getHost}")
          name <- Some(text(title)).filter(_.nonEmpty).toRight("no title")
        } yield Listed(url.toString, name, published)
      case other => Left(s"${other.size} cells, not 2")
    }

  /** @param base
    *   the address the page was read from, for its relative links
    */
  def read(html: String, base: String): Either[String, ReadPage] = {
    val from = URI.create(base)
    Table
      .findAllIn(html)
      .find(t => Header.findAllMatchIn(t).map(m => text(m.group(1))).toList == List("Date", "Title"))
      .toRight("no table with the columns Date and Title")
      .flatMap { table =>
        val read = Row
          .findAllMatchIn(table)
          .map(_.group(1))
          .filter(r => Cell.findFirstIn(r).isDefined)
          .map(r => row(Cell.findAllMatchIn(r).map(_.group(1)).toList, from).left.map(why => r -> why))
          .toVector
        val listed = read.collect { case Right(l) => l }.distinctBy(_.url)
        Either.cond(
          listed.nonEmpty,
          ReadPage(listed, read.collect { case Left(unread) => unread }),
          "the table has no row that can be read"
        )
      }
  }
}
