package medsignal.identity

import java.util.Locale

import scala.io.Source
import scala.util.Using
import scala.util.matching.Regex

/** Pure functions on drug name strings. Every comparison of two names in the project goes through these, so
  * that a name is written the same way wherever it is looked up.
  */
object DrugNames {

  private val Whitespace: Regex = """\s+""".r
  private val NotLetterOrDigit: Regex = "[^A-Z0-9]+".r
  private val InParentheses: Regex = """\([^)]*\)""".r
  private val Number: Regex = "[0-9]+".r
  private val NumberWithUnit: Regex = "[0-9]+([A-Z]+)".r

  /** The separators between the ingredients of a combination: backslash (written as its character code,
    * 0x5C), slash, plus, semicolon, and the words AND and WITH.
    */
  private val Separator: Regex = """[\x5C/+;]|\sAND\s|\sWITH\s""".r

  private val StripWordsResource = "/medsignal/identity/strip_words.txt"

  /** Unit, dose-form and salt words, upper case. Lines starting with `#` in the file are comments. */
  lazy val stripWords: Set[String] =
    Option(getClass.getResourceAsStream(StripWordsResource)) match {
      case None         => throw new IllegalStateException(s"no resource $StripWordsResource")
      case Some(stream) =>
        Using.resource(Source.fromInputStream(stream, "UTF-8")) { source =>
          source
            .getLines()
            .map(_.trim.toUpperCase(Locale.ROOT))
            .filter(line => line.nonEmpty && !line.startsWith("#"))
            .toSet
        }
    }

  /** The form a raw name is stored and joined under: trimmed, upper case, runs of whitespace as one space. */
  def key(s: String): String = Whitespace.replaceAllIn(s.trim.toUpperCase(Locale.ROOT), " ")

  /** `key`, then everything that is not a letter or digit becomes a space. `" Metformin-HCl  "` gives
    * `METFORMIN HCL`.
    */
  def normalize(s: String): String = NotLetterOrDigit.replaceAllIn(key(s), " ").trim

  /** `normalize` without text in parentheses and without dose, unit, form and salt tokens.
    * `METFORMIN HCL 500 MG TABLETS` gives `METFORMIN`. When nothing would be left, the normalized string is
    * returned unchanged.
    */
  def strip(s: String): String = {
    val kept = tokens(normalize(InParentheses.replaceAllIn(key(s), " "))).filterNot(removable)
    if (kept.isEmpty) normalize(s) else kept.mkString(" ")
  }

  /** The parts of a combination name, each as a `key`. A name with no separator gives itself. */
  def splitCombination(s: String): Seq[String] =
    Separator.split(key(s)).toSeq.map(_.trim).filter(_.nonEmpty)

  private def tokens(normalized: String): Seq[String] = normalized.split(' ').toSeq.filter(_.nonEmpty)

  private def removable(token: String): Boolean = token match {
    case Number()             => true
    case NumberWithUnit(unit) => stripWords(unit)
    case word                 => stripWords(word)
  }
}
