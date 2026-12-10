package medsignal.advanced.interactioncheck

import java.util.regex.Pattern

/** Whole-word, case-insensitive search for a drug or class name in label text. Pure; no Spark. */
object Mention {

  val MaxEvidence: Int = 300

  /** The words of the name, quoted, joined by any whitespace, between word boundaries. `None` for a blank
    * name.
    */
  private def pattern(name: String): Option[Pattern] = {
    val words = name.trim.split("\\s+").filter(_.nonEmpty)
    if (words.isEmpty) None
    else
      Some(
        Pattern.compile(
          words.map(Pattern.quote).mkString("\\b", "\\s+", "\\b"),
          Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        )
      )
  }

  /** The sentence around the first hit: the text between the nearest full stops, trimmed, at most 300
    * characters.
    */
  def find(text: String, name: String): Option[String] =
    pattern(name).flatMap { p =>
      val m = p.matcher(text)
      if (!m.find()) None
      else {
        val start = text.lastIndexOf('.', m.start() - 1) + 1
        val stop = text.indexOf('.', m.end()) match {
          case -1 => text.length
          case i  => i + 1
        }
        Some(text.substring(start, stop).replaceAll("\\s+", " ").trim.take(MaxEvidence))
      }
    }

  def mentions(text: String, name: String): Boolean = find(text, name).isDefined
}
