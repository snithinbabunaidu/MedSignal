package medsignal.labeltext.matcher

import scala.annotation.tailrec

import medsignal.labeltext.dictionary.Normalizer
import medsignal.labeltext.sentences.LabelSentence
import org.apache.spark.broadcast.Broadcast
import org.apache.spark.sql.{Dataset, SparkSession}

/** A dictionary term found in a label sentence. All offsets are into the section text.
  *
  * @param matchStart
  *   start of the matched words
  * @param sentenceStart
  *   start of the sentence
  */
final case class Mention(
    setId: String,
    version: Int,
    loinc: String,
    sentenceIndex: Int,
    term: String,
    matchStart: Int,
    matchEnd: Int,
    sentenceStart: Int,
    sentenceEnd: Int,
    sentence: String
)

/** Exact matching of normalized token sequences, leftmost-longest and non-overlapping. */
object Matcher {

  /** Bump on any rule change; part of the extractor version (L5). */
  val Version: Int = 2

  /** Tokens `firstToken` to `lastToken`, both inclusive, matched `term`. */
  final case class TokenMatch(firstToken: Int, lastToken: Int, term: String)

  def matchTokens(trie: Trie, tokens: IndexedSeq[String]): Seq[TokenMatch] = {

    /** The last position from `i` on whose node ends a key, walking as far as the trie allows. */
    @tailrec
    def longest(node: TrieNode, i: Int, best: Option[(Int, String)]): Option[(Int, String)] =
      if (i >= tokens.length) best
      else
        node.child(tokens(i)) match {
          case None       => best
          case Some(next) => longest(next, i + 1, next.term.map(t => (i, t)).orElse(best))
        }

    @tailrec
    def loop(i: Int, acc: Vector[TokenMatch]): Vector[TokenMatch] =
      if (i >= tokens.length) acc
      else
        longest(trie.root, i, None) match {
          case Some((j, term)) => loop(j + 1, acc :+ TokenMatch(i, j, term))
          case None            => loop(i + 1, acc)
        }

    loop(0, Vector.empty)
  }

  /** The dictionary matches of one sentence after the rules of `Refinement`. */
  def matchSentence(trie: Trie, s: LabelSentence, rules: Seq[MatchRule] = Refinement.all): Seq[Mention] = {
    val tokens = Normalizer.tokenize(s.text).toIndexedSeq
    val words = Words(s.text, tokens)
    Refinement(rules, trie, words, matchTokens(trie, tokens.map(_.norm))).map(m =>
      Mention(
        setId = s.setId,
        version = s.version,
        loinc = s.loinc,
        sentenceIndex = s.sentenceIndex,
        term = m.term,
        matchStart = s.startOffset + tokens(m.firstToken).start,
        matchEnd = s.startOffset + tokens(m.lastToken).end,
        sentenceStart = s.startOffset,
        sentenceEnd = s.endOffset,
        sentence = s.text
      )
    )
  }

  /** The trie is read from the broadcast once per partition. */
  def run(sentences: Dataset[LabelSentence], trie: Broadcast[Trie])(implicit
      spark: SparkSession
  ): Dataset[Mention] = {
    import spark.implicits._
    sentences.mapPartitions { rows =>
      val t = trie.value
      rows.flatMap(s => matchSentence(t, s))
    }
  }
}
