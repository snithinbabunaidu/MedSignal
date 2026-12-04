package medsignal.spike

import com.phasmidsoftware.xmldoc.json.{JsonLines, SparkSchema}
import com.phasmidsoftware.xmldoc.xml.{Extractor, GenericCData, GenericElement, GenericText, XmlStream}

import java.io.{File, FileInputStream}
import java.lang.management.ManagementFactory
import scala.util.Try
import scala.xml.XML

/** F5 spike: what XmlDoc gives for real DailyMed labels. */
object SplSpike:

  val contractCodes: Seq[String] = Seq("34066-1", "43685-7", "34084-4", "34073-7")
  val oldFormatCodes: Seq[String] = Seq("34071-1", "42232-9")
  val wantedCodes: Set[String] = (contractCodes ++ oldFormatCodes).toSet

  final case class ProductData(
      products: Seq[Product],
      activeIngredients: Seq[String],
      marketingCategories: Seq[String]
  )

  /** Elements that start and end a line. */
  private val blocks =
    Set("paragraph", "list", "item", "table", "tr", "caption", "br", "title", "text", "footnote")
  private val cells = Set("td", "th")

  /** The text of an element in document order: one line per block, one space between table cells. */
  def plainText(e: GenericElement): String = normalize(raw(e))

  /** The section's text followed by its subsections' titles and texts; the section's own title is left out.
    * Excerpts (the highlights copy of the section) are not part of it.
    */
  def sectionText(s: Section): String =
    (s.maybeText.map(plainText).toSeq ++ s.subsections.flatMap(titleAndText))
      .filter(_.nonEmpty)
      .mkString("\n")

  private def titleAndText(s: Section): Seq[String] =
    s.maybeTitle.map(plainText).toSeq :+ sectionText(s)

  private def raw(e: GenericElement): String =
    val inner = e.children.map {
      case GenericText(t) =>
        t.replaceAll("\\s", " ") // line breaks in the file are not line breaks in the text
      case GenericCData(t)       => t.replaceAll("\\s", " ")
      case child: GenericElement => raw(child)
    }.mkString
    if cells(e.tag) then s" ${inner.replace('\n', ' ')} "
    else if blocks(e.tag) then s"\n$inner\n"
    else inner

  private def normalize(s: String): String =
    s.split('\n').map(_.replaceAll("[\\s\\u00a0]+", " ").trim).filter(_.nonEmpty).mkString("\n")

  def readDocument(f: File): Try[SplDocument] =
    Try(XML.loadFile(f)).flatMap(Extractor.extract[SplDocument](_))

  private def select[T: Extractor](f: File, selector: String): Try[Seq[T]] =
    XmlStream
      .extractFrom[T, Seq[Try[T]]](selector, new FileInputStream(f))(_.toList)
      .flatMap(ts => Try(ts.map(_.get)))

  def readProducts(f: File): Try[ProductData] =
    for
      products <- select[Product](f, "manufacturedProduct/manufacturedProduct")
      ingredients <- select[Ingredient](f, "ingredient")
      approvals <- select[Approval](f, "approval")
    yield ProductData(
      products,
      ingredients.flatMap(_.activeName).distinct,
      approvals.flatMap(_.maybeCode).map(_._code).distinct
    )

  private val nda = "C73594"
  private val bla = "C73585"

  /** Approved as an NDA or BLA, and sold under a name other than its generic name. An NDA alone is not
    * enough: some NDA products are sold under the generic name.
    */
  def isBrand(p: ProductData): Boolean =
    p.marketingCategories.exists(Set(nda, bla)) && p.products.exists { product =>
      product.name.exists(n => product.genericName.forall(g => !g.equalsIgnoreCase(n)))
    }

  def labelSections(f: File): Try[Seq[LabelSection]] =
    for
      doc <- readDocument(f)
      products <- readProducts(f)
      setId <- required("setId", doc.maybeSetId.map(_._root))
      version <- required("versionNumber", doc.maybeVersionNumber.map(_._value))
      date <- required("effectiveTime", doc.maybeEffectiveTime.map(_._value))
    yield
      for
        s <- doc.sections
        loinc <- s.code.filter(wantedCodes).toSeq
        text = sectionText(s)
        if text.nonEmpty
      yield LabelSection(
        setId,
        version,
        date,
        doc.maybeTitle.map(plainText).getOrElse(""),
        products.activeIngredients,
        isBrand(products),
        loinc,
        s.maybeTitle.map(plainText).filter(_.nonEmpty),
        text
      )

  private def required[T](field: String, value: Option[T]): Try[T] =
    value.toRight(new NoSuchElementException(s"missing $field")).toTry

  /** Bytes allocated and best time of a run, after warming up. */
  private def cost(body: => Any): String =
    val threads = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]
    def once(): (Long, Long) =
      val (b0, t0) = (threads.getCurrentThreadAllocatedBytes, System.nanoTime)
      body
      (threads.getCurrentThreadAllocatedBytes - b0, System.nanoTime - t0)
    val runs = Seq.fill(40)(once()).drop(20)
    f"${runs.map(_._1).min / 1e6}%.1f MB allocated, ${runs.map(_._2).min / 1e6}%.1f ms"

  def main(args: Array[String]): Unit =
    args.map(new File(_)).foreach { f =>
      println(s"== ${f.getName} (${f.length / 1000} KB)")
      println(s"whole document: ${cost(readDocument(f).get)}")
      println(s"section stream: ${cost(select[Section](f, "section").get)}")
      val doc = readDocument(f).get
      println(s"setId=${doc.maybeSetId} version=${doc.maybeVersionNumber} date=${doc.maybeEffectiveTime}")
      val p = readProducts(f).get
      println(s"active=${p.activeIngredients} categories=${p.marketingCategories} isBrand=${isBrand(p)}")
      println(s"names=${p.products.map(x => (x.name, x.genericName)).distinct}")
      labelSections(f).get.foreach { s =>
        println(
          s"${s.loinc} ${s.sectionTitle} ${s.text.length} chars: ${s.text.take(200).replace('\n', '|')}"
        )
      }
    }
    args.headOption.map(new File(_)).flatMap(labelSections(_).get.headOption).foreach { s =>
      println(JsonLines.line(s.copy(text = s.text.take(120))))
      println(SparkSchema.ddl[LabelSection])
    }
