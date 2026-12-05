package medsignal.labeltext.sentences

import scala.annotation.tailrec

/** Start inclusive, end exclusive, as Java `String` indexes. */
final case class Span(start: Int, end: Int)

/** Splits section text into sentences, rule-based, in one left-to-right pass.
  *
  *   1. A run of `\n` or `\r` always ends a sentence.
  *   1. `.`, `!` or `?`, optionally followed by closing characters, then whitespace, then an upper-case
  *      letter, a digit, `(` or `[`, ends a sentence after the closing characters.
  *   1. A `.` after an abbreviation in `Abbreviations` or after a single letter is not a break.
  *   1. `;` and `:` never end a sentence.
  *   1. Spans are trimmed of whitespace; spans without a letter or digit are dropped.
  */
object SentenceSplitter {

  /** Bump on any rule change; part of the extractor version (L5). */
  val Version: Int = 1

  val Abbreviations: Set[String] = Set("e.g", "i.e", "vs", "cf", "approx", "fig", "dr", "inc", "u.s")

  /** Characters that may follow the end mark and still belong to the sentence. The curly forms are included
    * because label text uses them.
    */
  val Closers: Set[Char] = Set(')', ']', '"', '\'', '”', '’')

  private val Enders: Set[Char] = Set('.', '!', '?')

  def split(text: String): Seq[Span] = {
    val n = text.length

    def isBreakLine(c: Char): Boolean = c == '\n' || c == '\r'

    def isSpace(c: Char): Boolean = Character.isWhitespace(c) || Character.isSpaceChar(c)

    def opensSentence(c: Char): Boolean =
      Character.isUpperCase(c) || Character.isDigit(c) || c == '(' || c == '['

    @tailrec
    def skip(i: Int, p: Char => Boolean): Int = if (i < n && p(text.charAt(i))) skip(i + 1, p) else i

    /** The word before the dot at `dot`: letters and inner dots. */
    def wordBefore(dot: Int): String = {
      @tailrec
      def back(i: Int): Int =
        if (i > 0 && (Character.isLetter(text.charAt(i - 1)) || text.charAt(i - 1) == '.')) back(i - 1) else i
      text.substring(back(dot), dot).dropWhile(_ == '.').toLowerCase
    }

    def isAbbreviation(dot: Int): Boolean = {
      val word = wordBefore(dot)
      Abbreviations.contains(word) || (word.length == 1 && Character.isLetter(word.charAt(0)))
    }

    /** The end of the sentence when position `i` holds an end mark that breaks, else `None`. */
    def softBreak(i: Int): Option[Int] =
      if (!Enders.contains(text.charAt(i)) || (text.charAt(i) == '.' && isAbbreviation(i))) None
      else {
        val end = skip(i + 1, Closers.contains)
        val next = skip(end, c => isSpace(c) && !isBreakLine(c))
        if (next > end && next < n && opensSentence(text.charAt(next))) Some(end) else None
      }

    @tailrec
    def loop(i: Int, start: Int, acc: Vector[Span]): Vector[Span] =
      if (i >= n) acc :+ Span(start, n)
      else if (isBreakLine(text.charAt(i))) {
        val next = skip(i, isBreakLine)
        loop(next, next, acc :+ Span(start, i))
      } else
        softBreak(i) match {
          case Some(end) => loop(end, end, acc :+ Span(start, end))
          case None      => loop(i + 1, start, acc)
        }

    def trim(s: Span): Span = {
      val start = skip(s.start, isSpace).min(s.end)
      @tailrec
      def back(e: Int): Int = if (e > start && isSpace(text.charAt(e - 1))) back(e - 1) else e
      Span(start, back(s.end))
    }

    def hasContent(s: Span): Boolean =
      (s.start until s.end).exists(i => Character.isLetterOrDigit(text.charAt(i)))

    loop(0, 0, Vector.empty).map(trim).filter(hasContent)
  }
}
