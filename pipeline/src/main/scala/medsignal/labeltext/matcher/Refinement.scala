package medsignal.labeltext.matcher

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Locale
import java.util.regex.Pattern

import scala.annotation.tailrec
import scala.util.Using

import medsignal.labeltext.dictionary.{Normalizer, Token}

/** One sentence as the rules see it: its text and its tokens. */
final case class Words(text: String, tokens: IndexedSeq[Token]) {

  /** The words as written, in lower case. */
  val surface: IndexedSeq[String] = tokens.map(t => text.substring(t.start, t.end).toLowerCase(Locale.ROOT))

  /** The characters between token `i` and the token after it. */
  def gap(i: Int): String =
    if (i < 0 || i + 1 >= tokens.length) "" else text.substring(tokens(i).end, tokens(i + 1).start)

  /** Whether clause punctuation stands anywhere between the first and the last of these tokens. */
  def punctuated(first: Int, last: Int, marks: String): Boolean =
    (first until last).exists(i => gap(i).exists(c => marks.indexOf(c.toInt) >= 0))
}

/** A rule applied to the dictionary matches of one sentence: it may drop a match or put another in its place.
  */
trait MatchRule {
  def name: String
  def apply(trie: Trie, words: Words, matches: Seq[Matcher.TokenMatch]): Seq[Matcher.TokenMatch]
}

/** The rules that follow dictionary matching, in the order they apply. Pure; no Spark. */
object Refinement {

  import Matcher.TokenMatch

  private def resourceLines(name: String): Seq[String] = {
    val path = s"medsignal/labeltext/matcher/$name"
    Using.resource(
      Option(getClass.getClassLoader.getResourceAsStream(path))
        .getOrElse(throw new IllegalStateException(s"no classpath resource $path"))
    )(in => new String(in.readAllBytes(), UTF_8).linesIterator.map(_.trim).filter(_.nonEmpty).toVector)
  }

  /** A trie of fixed phrases, used to find headings and measurement names with the matcher's own walk. */
  private def phraseTrie(entries: Seq[(String, String)]): Trie =
    Trie.build(entries.map { case (phrase, value) =>
      medsignal.labeltext.dictionary.DictionaryEntry(Normalizer.key(phrase), value, "rule")
    })

  private lazy val headingTrie: Trie = phraseTrie(resourceLines("headings.txt").map(h => h -> h))

  private lazy val measureTrie: Trie =
    phraseTrie(resourceLines("measurements.csv").drop(1).map { l =>
      val c = l.split(",", 2)
      c(0) -> c(1)
    })

  private def overlaps(a: TokenMatch, b: TokenMatch): Boolean =
    a.firstToken <= b.lastToken && b.firstToken <= a.lastToken

  /** A class heading of a reaction table ("Nervous system disorders") names no reaction. */
  object Headings extends MatchRule {
    val name = "class headings"

    def apply(trie: Trie, words: Words, matches: Seq[TokenMatch]): Seq[TokenMatch] = {
      val headings = Matcher.matchTokens(headingTrie, words.tokens.map(_.norm))
      matches.filterNot(m => headings.exists(overlaps(_, m)))
    }
  }

  /** A laboratory or vital sign measurement is a reaction only with a direction: "increased ALT and AST" is
    * two "increased" terms, and a bare "ALT" is none.
    */
  object Measurements extends MatchRule {
    val name = "measurement direction"

    private val Up = Set(
      "increase",
      "increased",
      "increases",
      "increasing",
      "elevated",
      "elevation",
      "elevations",
      "raised",
      "rise",
      "rises",
      "gain",
      "prolonged",
      "prolongation",
      "high"
    )
    private val Down = Set(
      "decrease",
      "decreased",
      "decreases",
      "decreasing",
      "reduced",
      "reduction",
      "reductions",
      "lowered",
      "low",
      "fall",
      "drop",
      "loss"
    )

    /** Words that may stand between a direction and the measurement it belongs to. */
    private val Linking = Set(
      "a",
      "an",
      "the",
      "in",
      "of",
      "and",
      "or",
      "serum",
      "blood",
      "plasma",
      "total",
      "liver",
      "hepatic",
      "level",
      "levels",
      "value",
      "values",
      "concentration",
      "concentrations",
      "was",
      "were",
      "is",
      "are",
      "has",
      "have",
      "been",
      "also",
      "both",
      "mean",
      "test",
      "tests",
      "interval"
    )

    private val Reach = 10
    private val Stops = ";:."

    private def inParentheses(words: Words, i: Int): Boolean = {
      val before = words.text.substring(0, words.tokens(i).start)
      before.count(_ == '(') > before.count(_ == ')')
    }

    /** The first direction word met walking from `from` in steps of `step`, passing only linking words, other
      * measurements and parentheses.
      */
    private def direction(words: Words, from: Int, step: Int, others: Set[Int]): Option[Boolean] = {
      @tailrec
      def walk(i: Int, left: Int): Option[Boolean] =
        if (left == 0 || i < 0 || i >= words.tokens.length) None
        else if (words.gap(if (step > 0) i - 1 else i).exists(c => Stops.indexOf(c.toInt) >= 0)) None
        else if (Up(words.surface(i))) Some(true)
        else if (Down(words.surface(i))) Some(false)
        else if (Linking(words.surface(i)) || others(i) || inParentheses(words, i)) walk(i + step, left - 1)
        else None
      walk(from, Reach)
    }

    def apply(trie: Trie, words: Words, matches: Seq[TokenMatch]): Seq[TokenMatch] = {
      val found = Matcher.matchTokens(measureTrie, words.tokens.map(_.norm))
      val measured = found.flatMap(f => f.firstToken to f.lastToken).toSet

      /** A dictionary match that says more than the measurement, such as a term ending in INCREASED. */
      def says(m: TokenMatch, f: TokenMatch): Boolean =
        overlaps(m, f) && (m.firstToken < f.firstToken || m.lastToken > f.lastToken)

      val open = found.filterNot(f => matches.exists(says(_, f)))
      /* The word right after the measurement, in the same clause, outranks an earlier one: "weight loss and
       * weight gain".
       */
      def next(f: TokenMatch): Option[Boolean] = {
        val i = f.lastToken + 1
        if (i >= words.tokens.length || words.gap(f.lastToken).exists(c => ",;:.".indexOf(c.toInt) >= 0)) None
        else if (Up(words.surface(i))) Some(true)
        else if (Down(words.surface(i))) Some(false)
        else None
      }

      val resolved = open.flatMap { f =>
        val up = next(f)
          .orElse(direction(words, f.firstToken - 1, -1, measured))
          .orElse(direction(words, f.lastToken + 1, 1, measured))
        up.flatMap(u => trie.lookup(Normalizer.key(s"${f.term} ${if (u) "increased" else "decreased"}")))
          .orElse(
            up.filter(identity)
              .flatMap(_ => trie.lookup(Normalizer.key(s"${f.term} prolonged")))
          )
          .map(TokenMatch(f.firstToken, f.lastToken, _))
      }
      (matches.filterNot(m => open.exists(overlaps(_, m))) ++ resolved).sortBy(_.firstToken)
    }
  }

  /** A term is not read across clause punctuation: "cough, sinus pain" has no "pain sinus" reordering. */
  object ClauseBounds extends MatchRule {
    val name = "clause punctuation"

    private val Marks = ",;:()[]"

    def apply(trie: Trie, words: Words, matches: Seq[TokenMatch]): Seq[TokenMatch] =
      matches.flatMap { m =>
        if (!words.punctuated(m.firstToken, m.lastToken, Marks)) Seq(m) else within(trie, words, m)
      }

    /** The matches inside each clause of a match that crosses one, so that its words are not lost. */
    private def within(trie: Trie, words: Words, m: TokenMatch): Seq[TokenMatch] = {
      val starts = m.firstToken +:
        (m.firstToken until m.lastToken)
          .filter(i => words.punctuated(i, i + 1, Marks))
          .map(_ + 1)
      starts.zip(starts.drop(1) :+ (m.lastToken + 1)).flatMap { case (from, until) =>
        Matcher
          .matchTokens(trie, words.tokens.slice(from, until).map(_.norm))
          .map(t => TokenMatch(t.firstToken + from, t.lastToken + from, t.term))
      }
    }
  }

  /** A condition that describes who was treated, or why, is not a reaction: "patients with asthma". */
  object Population extends MatchRule {
    val name = "population and indication"

    private val Cues: Seq[Seq[String]] = Seq(
      "patients with",
      "patients who have",
      "patients who had",
      "subjects with",
      "women with",
      "men with",
      "persons with",
      "people with",
      "children with",
      "adults with",
      "those with",
      "older with",
      "treatment of",
      "treatment for",
      "prevention of",
      "prophylaxis of",
      "prophylaxis for",
      "management of",
      "history of",
      "indicated for",
      "trial in",
      "trials in",
      "study in",
      "studies in",
      "exacerbation of",
      "exacerbations of",
      "complications of"
    ).map(_.split(' ').toSeq)

    /** At most this many words between a cue and the condition ("patients with moderate to severe asthma").
      */
    private val Reach = 3

    private def cued(words: Words, m: TokenMatch): Boolean =
      Cues.exists { cue =>
        (0 to Reach).exists { between =>
          val start = m.firstToken - between - cue.length
          start >= 0 && words.surface.slice(start, start + cue.length) == cue &&
          !words.punctuated(start, m.firstToken, ",;:.")
        }
      }

    def apply(trie: Trie, words: Words, matches: Seq[TokenMatch]): Seq[TokenMatch] = {
      val conjunctions = Set("and", "or", "a", "an", "the")

      /** Joined to a dropped condition by "and" or "or" alone: "patients with asthma or epilepsy". */
      def joined(last: Int, m: TokenMatch): Boolean = {
        val between = words.surface.slice(last + 1, m.firstToken)
        between.exists(w => w == "and" || w == "or") && between.forall(conjunctions) &&
        !words.punctuated(last, m.firstToken, ";:.")
      }

      matches
        .foldLeft((Vector.empty[TokenMatch], Option.empty[Int])) { case ((kept, dropped), m) =>
          if (cued(words, m) || dropped.exists(joined(_, m))) (kept, Some(m.lastToken))
          else (kept :+ m, None)
        }
        ._1
    }
  }

  /** Reactions of the comparator or placebo only. */
  object Comparator extends MatchRule {
    val name = "comparator only"

    private val Sentence = Pattern.compile(
      "(more (frequent(ly)?|common(ly)?|often) (in|on|with|among) (the )?(patients (receiving|on|taking) )?(placebo|comparator))" +
        "|(equally or more frequent)|(comparator (arm|group))|((only|exclusively) (in|on|with) (the )?(placebo|comparator))",
      Pattern.CASE_INSENSITIVE
    )

    def apply(trie: Trie, words: Words, matches: Seq[TokenMatch]): Seq[TokenMatch] =
      if (Sentence.matcher(words.text).find()) Seq.empty else matches
  }

  /** What follows "defined as" or "required assistance" explains an event; it is not a reported reaction. */
  object Definitions extends MatchRule {
    val name = "definitions"

    private val Cue = Pattern.compile(
      "defined as|requir(ed|ing) (the )?(medical )?(assistance|intervention of another)",
      Pattern.CASE_INSENSITIVE
    )

    def apply(trie: Trie, words: Words, matches: Seq[TokenMatch]): Seq[TokenMatch] = {
      val m = Cue.matcher(words.text)
      if (!m.find()) matches
      else {
        val from = m.end
        matches.filter(t => words.tokens(t.firstToken).start < from)
      }
    }
  }

  /** A line that only points to the indications ("Acute sinusitis [see Indications and Usage (1.12)]") names
    * what the drug treats.
    */
  object IndicationPointers extends MatchRule {
    val name = "indication pointers"

    private val Pointer = Pattern.compile("see\\s+indications(\\s+and\\s+usage)?", Pattern.CASE_INSENSITIVE)

    def apply(trie: Trie, words: Words, matches: Seq[TokenMatch]): Seq[TokenMatch] =
      if (Pointer.matcher(words.text).find()) Seq.empty else matches
  }

  val all: Seq[MatchRule] =
    Seq(Headings, Measurements, ClauseBounds, Population, Comparator, Definitions, IndicationPointers)

  def apply(rules: Seq[MatchRule], trie: Trie, words: Words, matches: Seq[TokenMatch]): Seq[TokenMatch] =
    rules.foldLeft(matches)((acc, rule) => rule.apply(trie, words, acc))
}
