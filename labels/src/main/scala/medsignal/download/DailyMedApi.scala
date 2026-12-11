package medsignal.download

import io.circe.{Decoder, DecodingFailure}
import io.circe.parser.decode

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

final case class SplRef(setId: String, currentVersion: Int, title: String, publishedDate: String)
final case class SplVersion(version: Int, publishedDate: String)

/** DailyMed web services v2: the calls this module makes and their responses. */
object DailyMedApi:

  val prescriptionCode = "34391-3"

  /** The code above, and the one that some versions up to 2010 have: human prescription drug label with
    * highlights.
    */
  val prescriptionCodes: Set[String] = Set(prescriptionCode, "45129-4")

  /** Marketing categories of brand candidates: NDA and BLA. */
  val brandCategories: Seq[String] = Seq("C73594", "C73585")

  private val site = "https://dailymed.nlm.nih.gov/dailymed"
  private val services = s"$site/services/v2"

  /** The labels of an ingredient by its RxNorm id. This is the search to use: it finds the labels whose
    * generic name is not the ingredient's (Depakote, divalproex sodium, for valproate).
    */
  def rxcuiListUrl(rxcui: String, page: Int): String =
    list(s"rxcui=${URLEncoder.encode(rxcui, StandardCharsets.UTF_8)}", page)

  /** The labels found by a name. Only for an ingredient whose RxNorm id finds nothing. */
  def listUrl(ingredient: String, page: Int): String =
    list(s"drug_name=${URLEncoder.encode(ingredient, StandardCharsets.UTF_8)}", page)

  private def list(query: String, page: Int): String =
    s"$services/spls.json?$query&doctype=$prescriptionCode&pagesize=100&page=$page"

  /** A list call restricted to one marketing category. */
  def brandListUrl(listUrl: String, category: String): String =
    s"$listUrl&marketing_category_code=$category"

  def historyUrl(setId: String): String = s"$services/spls/$setId/history.json"

  def versionUrl(setId: String, version: Int): String =
    s"$site/getFile.cfm?setid=$setId&type=zip&version=$version"

  // the set id becomes a folder name, so anything else is refused; a few real ones have no dashes
  private val setIdFormat = "[0-9A-Fa-f]{8}(-?[0-9A-Fa-f]{4}){3}-?[0-9A-Fa-f]{12}".r

  private given Decoder[SplRef] = Decoder.instance { c =>
    for
      id <- c.get[String]("setid")
      _ <- Either.cond(setIdFormat.matches(id), (), DecodingFailure(s"bad setid $id", c.history))
      version <- c.get[Int]("spl_version")
      title <- c.get[String]("title")
      date <- c.get[String]("published_date")
    yield SplRef(id.toLowerCase, version, title, date)
  }

  private given Decoder[SplVersion] = Decoder.forProduct2("spl_version", "published_date")(SplVersion.apply)

  private val listDecoder: Decoder[(Seq[SplRef], Int)] = Decoder.instance { c =>
    for
      refs <- c.get[Seq[SplRef]]("data")
      pages <- c.downField("metadata").get[Int]("total_pages")
    yield (refs, pages)
  }

  private val historyDecoder: Decoder[Seq[SplVersion]] =
    Decoder.instance { c =>
      for
        pages <- c.downField("metadata").get[Int]("total_pages")
        _ <- Either.cond(pages <= 1, (), DecodingFailure(s"history has $pages pages", c.history))
        versions <- c.downField("data").get[Seq[SplVersion]]("history")
      yield versions
    }

  /** The labels on a page and the total number of pages. */
  def decodeList(json: String): Either[String, (Seq[SplRef], Int)] =
    decode(json)(using listDecoder).left.map(e => s"list response: ${e.getMessage}")

  /** The versions of a label, oldest first. */
  def decodeHistory(json: String): Either[String, Seq[SplVersion]] =
    decode(json)(using historyDecoder)
      .map(_.distinctBy(_.version).sortBy(_.version))
      .left
      .map(e => s"history response: ${e.getMessage}")
