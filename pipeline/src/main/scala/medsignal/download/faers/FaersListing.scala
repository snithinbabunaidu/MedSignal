package medsignal.download.faers

import java.net.URI

import scala.util.Try

/** Reads the FDA's FAERS quarterly data page. Pure: no network. */
object FaersListing {

  // The links are taken from the page, never built from a pattern: the letter case of "q" in the file
  // name varies from quarter to quarter.
  private val Link = """(?i)href\s*=\s*["']([^"']*faers_ascii_(\d{4})q([1-4])\.zip)["']""".r

  /** Every quarterly ASCII zip the page links to, from `first` on, oldest first.
    *
    * A relative link is resolved against `pageUrl`. A quarter linked more than once is kept once.
    */
  def links(html: String, pageUrl: String, first: FaersQuarter): Seq[(FaersQuarter, String)] = {
    val found = for {
      m <- Link.findAllMatchIn(html).toSeq
      url <- Try(new URI(pageUrl).resolve(m.group(1).trim).toString).toOption
    } yield (FaersQuarter(m.group(2).toInt, m.group(3).toInt), url)

    found
      .filter { case (quarter, _) => FaersQuarter.ordering.gteq(quarter, first) }
      .groupBy { case (quarter, _) => quarter }
      .toSeq
      .map { case (quarter, sameQuarter) => (quarter, sameQuarter.head._2) }
      .sortBy { case (quarter, _) => quarter }
  }
}
