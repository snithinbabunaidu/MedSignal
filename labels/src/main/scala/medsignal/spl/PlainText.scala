package medsignal.spl

import com.phasmidsoftware.xmldoc.xml.{GenericCData, GenericElement, GenericText}

/** The text of an element. Label extraction stores offsets into it, so the rules must not change. */
object PlainText:

  private val blocks =
    Set("paragraph", "list", "item", "table", "tr", "caption", "br", "title", "text", "footnote")
  private val cells = Set("td", "th")

  /** One line per block and one space between table cells. No space is added at inline elements, because
    * labels break words at them.
    */
  def render(element: GenericElement): String = normalize(raw(element, inItem = false))

  private def raw(e: GenericElement, inItem: Boolean): String =
    val inner = e.children.map {
      case GenericText(t)        => t.replaceAll("\\s", " ") // a line break in the file is only a space
      case GenericCData(t)       => t.replaceAll("\\s", " ")
      case child: GenericElement => raw(child, inItem = e.tag == "item")
    }.mkString
    if cells(e.tag) then s" ${inner.replace('\n', ' ')} "
    else if e.tag == "caption" && inItem then s"$inner " // the bullet of the item
    else if blocks(e.tag) then s"\n$inner\n"
    else inner

  private def normalize(s: String): String =
    s.split('\n').map(_.replaceAll("[\\s\\u00a0]+", " ").trim).filter(_.nonEmpty).mkString("\n")
