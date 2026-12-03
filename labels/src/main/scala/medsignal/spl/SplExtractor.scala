package medsignal.spl

import com.phasmidsoftware.xmldoc.xml.{Extractor, GenericElement, XmlStream}

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import scala.util.Try
import scala.xml.XML

/** One label as records, or the reason why not. */
object SplExtractor:

  private val brandCategories = Set("C73594", "C73585") // NDA, BLA

  private final case class ProductData(activeIngredients: Seq[String], isBrand: Boolean)

  /** The set id is in lower case, as in the manifest: versions of one label spell it both ways. */
  def extract(file: String, xml: String): Either[LabelReject, Seq[LabelSection]] =
    val result = for
      doc <- parsed(Try(XML.loadString(xml)).flatMap(Extractor.extract[SplDocument](_)))
      setId <- doc.maybeSetId.map(_._root.trim.toLowerCase).filter(_.nonEmpty).toRight("missing setId")
      versionText <- doc.maybeVersionNumber
        .map(_._value.trim)
        .filter(_.nonEmpty)
        .toRight("missing versionNumber")
      version <- versionText.toIntOption.toRight("versionNumber is not a number")
      date <- doc.maybeEffectiveTime.map(_._value.trim).filter(_.nonEmpty).toRight("missing effectiveTime")
      products <- parsed(products(xml))
      records = wanted(doc).map { case (loinc, section, text) =>
        LabelSection(
          setId,
          version,
          date,
          doc.maybeTitle.map(PlainText.render).getOrElse(""),
          products.activeIngredients,
          products.isBrand,
          loinc,
          section.maybeTitle.map(PlainText.render).filter(_.nonEmpty),
          text
        )
      }
      _ <- Either.cond(records.nonEmpty, (), "no wanted section")
    yield records
    result.left.map(reason => LabelReject(file, reason, xml.take(500)))

  private def parsed[T](t: Try[T]): Either[String, T] =
    t.toEither.left.map(e => s"xml parse: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}")

  /** The wanted sections that have text. One inside a section of the same code is left out, because the outer
    * text holds it.
    */
  private def wanted(doc: SplDocument): Seq[(String, Section, String)] =
    def walk(outer: Set[String])(s: Section): Seq[(String, Section, String)] =
      val code = s.code.filter(LabelSection.wantedCodes)
      val own = code.filterNot(outer).map(c => (c, s, text(s))).filter(_._3.nonEmpty)
      own.toSeq ++ s.subsections.flatMap(walk(outer ++ code))
    doc.topSections.flatMap(walk(Set.empty))

  /** The section's text, then each subsection's title and text. */
  private def text(s: Section): String =
    val parts = s.maybeText.map(PlainText.render).toSeq ++
      s.subsections.flatMap(sub => sub.maybeTitle.map(PlainText.render).toSeq :+ text(sub))
    parts.filter(_.nonEmpty).mkString("\n")

  private def products(xml: String): Try[ProductData] =
    for
      ingredients <- select[Ingredient](xml, "ingredient")
      old <- select[OldActiveIngredient](xml, "activeIngredient")
      approvals <- select[Approval](xml, "approval")
      found <- select[Product](xml, "manufacturedProduct/manufacturedProduct")
    yield
      val active = ingredients
        .filter(_._classCode.startsWith("ACTI"))
        .flatMap(_.maybeIngredientSubstance)
        .concat(old.flatMap(_.maybeActiveIngredientSubstance))
        .flatMap(_.maybeName)
        .map(name)
        .filter(_.nonEmpty)
        .distinct
      val approved = approvals.flatMap(_.maybeCode).map(_._code).exists(brandCategories)
      ProductData(active, approved && found.exists(hasOwnName))

  /** Sold under a name other than its generic name. */
  private def hasOwnName(p: Product): Boolean =
    val generic = p.maybeAsEntityWithGeneric.flatMap(_.maybeGenericMedicine).flatMap(_.maybeName).map(name)
    p.maybeName.map(name).exists(n => generic.forall(g => !g.equalsIgnoreCase(n)))

  private def name(e: GenericElement): String = PlainText.render(e)

  private def select[T: Extractor](xml: String, selector: String): Try[Seq[T]] =
    XmlStream
      .extractFrom[T, Seq[Try[T]]](
        selector,
        new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))
      )(_.toList)
      .flatMap(ts => Try(ts.map(_.get)))
