package medsignal.labeltext.negation

import java.util.Locale
import java.util.regex.Pattern

import scala.annotation.tailrec

/** Why a mention is negated: the trigger phrase and whether it came before (`pre`) or after (`post`). */
final case class NegationHit(trigger: String, kind: String)

/** Whether a reaction mention is negated by its own sentence. Pure; no Spark. */
object Negation {

  /** Bump on any change to the rules or to `NegationRules`; part of the extractor version (L5). */
  val Version: Int = 2

  /** Maximum number of tokens between a trigger and the mention. */
  val Window: Int = 6

  /** The same, along a comma-separated list. */
  val ListWindow: Int = 25

  /** A word or a `;`. ASCII letters, matched without regard to case, so that offsets stay those of the text.
    */
  private val TokenPattern = Pattern.compile("[a-z0-9]+(?:'[a-z]+)*|;", Pattern.CASE_INSENSITIVE)

  private final case class Tok(start: Int, end: Int, text: String)
  private final case class Phrase(first: Int, last: Int, kind: String, text: String)

  def isNegated(sentence: String, mentionStart: Int, mentionEnd: Int): Boolean =
    explain(sentence, mentionStart, mentionEnd).isDefined

  /** The nearest trigger that negates the mention at [`mentionStart`, `mentionEnd`) of `sentence`, pre before
    * post on a tie.
    */
  def explain(sentence: String, mentionStart: Int, mentionEnd: Int): Option[NegationHit] = {
    val tokens = tokenize(sentence)
    val inMention = tokens.indices.filter(i => tokens(i).start < mentionEnd && tokens(i).end > mentionStart)
    if (inMention.isEmpty) None
    else {
      val (m1, m2) = (inMention.head, inMention.last)
      val phrases = mark(tokens.map(_.text), m1, m2)
      def terminated(from: Int, to: Int): Boolean =
        (from to to).exists(i => NegationRules.terminators.contains(tokens(i).text))

      /* A trigger written in parentheses does not reach a mention outside them. */
      def enclosed(p: Phrase): Boolean = {
        val at = tokens(p.first).start
        val open = sentence.lastIndexOf('(', at)
        val close = if (open < 0) -1 else sentence.indexOf(')', open)
        close >= at && mentionStart > close
      }

      /* The words from a trigger to the mention are a list when they hold a comma and no verb. */
      def listed(from: Int): Boolean = {
        val between = tokens.slice(from, m1)
        m1 - from <= ListWindow &&
        sentence.substring(tokens(from).start, tokens(m1).start).contains(',') &&
        !between.exists(t => NegationRules.listBreakers.contains(t.text))
      }

      val pre = phrases.collect {
        case p
            if p.kind == NegationRules.Pre && p.last < m1 && (m1 - p.last - 1 <= Window || listed(
              p.last + 1
            )) &&
              !terminated(p.last + 1, m1 - 1) && !enclosed(p) =>
          (m1 - p.last - 1, 0, NegationHit(p.text, NegationRules.Pre))
      }
      val post = phrases.collect {
        case p
            if p.kind == NegationRules.Post && p.first > m2 && p.first - m2 - 1 <= Window &&
              !terminated(m2 + 1, p.first - 1) =>
          (p.first - m2 - 1, 1, NegationHit(p.text, NegationRules.Post))
      }
      (pre ++ post).sortBy(h => (h._1, h._2)).headOption.map(_._3)
    }
  }

  private def tokenize(sentence: String): Vector[Tok] = {
    val m = TokenPattern.matcher(Option(sentence).getOrElse(""))
    @tailrec
    def loop(acc: Vector[Tok]): Vector[Tok] =
      if (m.find()) loop(acc :+ Tok(m.start, m.end, m.group.toLowerCase(Locale.ROOT))) else acc
    loop(Vector.empty)
  }

  /** Phrases marked left to right: at each position the longest phrase that starts there and lies wholly
    * outside the mention wins (pseudo-triggers first on equal length) and consumes its tokens.
    */
  private def mark(words: Vector[String], m1: Int, m2: Int): Vector[Phrase] = {
    def outsideMention(first: Int, last: Int): Boolean = last < m1 || first > m2

    def at(i: Int): Option[Phrase] =
      NegationRules.all
        .filter { case (phrase, _) =>
          val last = i + phrase.length - 1
          last < words.length && outsideMention(i, last) && words.slice(i, last + 1) == phrase
        }
        .sortBy { case (phrase, _) => -phrase.length }
        .headOption
        .map { case (phrase, kind) => Phrase(i, i + phrase.length - 1, kind, phrase.mkString(" ")) }

    @tailrec
    def loop(i: Int, acc: Vector[Phrase]): Vector[Phrase] =
      if (i >= words.length) acc
      else
        at(i) match {
          case Some(p) => loop(p.last + 1, acc :+ p)
          case None    => loop(i + 1, acc)
        }

    loop(0, Vector.empty)
  }
}
