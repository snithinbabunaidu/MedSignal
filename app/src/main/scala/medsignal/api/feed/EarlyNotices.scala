package medsignal.api.feed

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.time.{LocalDateTime, ZoneOffset, ZonedDateTime}
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

import scala.util.Try

import org.w3c.dom.{Element, NodeList}

/** A company announcement that FDA posted and has not classified yet. `publishedAt` is UTC. */
final case class Announcement(
    link: String,
    title: String,
    company: Option[String],
    product: Option[String],
    publishedAt: LocalDateTime,
    summary: Option[String]
)

/** Reads FDA's RSS feed of recalls, market withdrawals and safety alerts. Pure.
  *
  * The feed covers food, devices and cosmetics too and names no product type. An item is left out only when
  * its words point to one of those and none point to a drug; when unsure it is kept.
  */
object EarlyNotices:

  val Url = "https://www.fda.gov/about-fda/contact-fda/stay-informed/rss-feeds/recalls/rss.xml"

  private def words(alternatives: String) = s"(?i)\\b(?:$alternatives)\\b".r

  private val Drug = words(
    "drugs?|tablets?|capsules?|caplets?|injections?|injectables?|vials?|syringes?|ampules?|ophthalmic|" +
      "eye ?drops|nasal|inhalers?|inhalation|ointment|oral (?:solution|suspension)|suspension|syrup|" +
      "infusion bags?|intravenous|IV bags?|NDC|USP|Rx|prescription|pharmacy|pharmaceuticals?|compounded|" +
      "sterility|sterile|antacid|laxative|magnesia|sanitizer|antiseptic|sildenafil|tadalafil|sibutramine"
  )

  private val NotDrug = words(
    "foods?|allergens?|allergy alert|salmonella|listeria|e\\. ?coli|sesame|eggs?|milk|dairy|peanuts?|" +
      "tree nuts?|almonds?|cashews?|walnuts?|pecans?|wheat|soy|cheese|salads?|sandwich(?:es)?|sauce|relish|" +
      "hummus|croissants?|bread|cakes?|cookies?|chocolate|candy|ice cream|seafood|fish|shrimp|oysters?|" +
      "meat|chicken|beef|pork|fruits?|vegetables?|juice|snacks?|nutrition|cereal|flour|spices?|breakfast|" +
      "cherr(?:y|ies)|berr(?:y|ies)|protein bars?|" +
      "cats?|dogs?|pets?|cosmetics?|pacemakers?|catheters?|infusion pumps?|ventilators?"
  )

  def isDrug(title: String, summary: String): Boolean =
    // "the U.S. Food and Drug Administration" says nothing about the product
    val text = s"$title $summary".replaceAll("(?i)food and drug administration", "FDA")
    Drug.findFirstIn(text).isDefined || NotDrug.findFirstIn(text).isEmpty

  private val Company =
    ("(?i)^(.{2,80}?),? (?:(?:is )?(?:voluntarily )?(?:issu|recall|initiat|expand|announc|conduct)\\w*" +
      "|voluntarily|issues?)\\b").r

  private val Product =
    "(?i)\\brecall(?:s|ing)? (?:of )?(.{3,160}?)(?: nationwide)? (?:due to|because)\\b".r

  /** RSS dates name their zone, "EST", or give its offset. */
  private val Dates = List(
    DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss zzz", Locale.US),
    DateTimeFormatter.RFC_1123_DATE_TIME
  )

  private def published(text: String): Option[LocalDateTime] =
    Dates.view
      .flatMap(f => Try(ZonedDateTime.parse(text.trim, f)).toOption)
      .headOption
      .map(_.withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime)

  /** No DTD and nothing outside the document: the text comes from the network. */
  private def document(xml: String): Either[String, Element] =
    Try {
      val factory = DocumentBuilderFactory.newInstance()
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
      factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
      factory.setXIncludeAware(false)
      factory.setExpandEntityReferences(false)
      val builder = factory.newDocumentBuilder()
      // the default handler prints to stderr
      builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler)
      builder.parse(new ByteArrayInputStream(xml.getBytes(UTF_8))).getDocumentElement
    }.toEither.left.map(_ => "the FDA feed is not the XML expected")

  private def elements(list: NodeList): List[Element] =
    (0 until list.getLength).toList.map(list.item).collect { case e: Element => e }

  private def child(of: Element, name: String): Option[String] =
    elements(of.getElementsByTagName(name)).headOption.map(_.getTextContent.trim).filter(_.nonEmpty)

  private def plain(text: String): String =
    text.replaceAll("<[^>]*>", " ").replace("&amp;", "&").replaceAll("\\s+", " ").trim

  private def item(e: Element): Option[Announcement] =
    for
      title <- child(e, "title").map(plain)
      // only FDA's own pages: the link is shown to be followed
      link <- child(e, "link")
        .map(_.replaceFirst("^http://", "https://"))
        .filter(_.startsWith("https://www.fda.gov/"))
      at <- child(e, "pubDate").flatMap(published)
    yield Announcement(
      link,
      title,
      Company.findFirstMatchIn(title).map(_.group(1).trim),
      Product.findFirstMatchIn(title).map(_.group(1).trim),
      at,
      child(e, "description").map(plain)
    )

  /** Every item of the feed; an error when the feed no longer looks as it did. */
  def parse(xml: String): Either[String, List[Announcement]] =
    document(xml).flatMap { root =>
      val items = elements(root.getElementsByTagName("item"))
      val read = items.flatMap(item)
      if root.getTagName != "rss" || items.isEmpty then Left("the FDA feed has no items: its layout changed")
      else if read.size < items.size then
        Left(s"${items.size - read.size} of ${items.size} FDA feed items could not be read: layout changed")
      else Right(read)
    }
