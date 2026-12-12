package medsignal.labeltext.labeled

import medsignal.labeltext.matcher.{MatchRule, Matcher, Refinement, Trie}
import medsignal.labeltext.negation.Negation
import medsignal.labeltext.sentences.{Loinc, Sentences}
import medsignal.raw.labels.LabelSection
import org.apache.spark.broadcast.Broadcast
import org.apache.spark.sql.{Dataset, SparkSession}

/** Sections to mentions to one chosen row per term. Used by L5, L7 and C3. */
object LabelExtractor {

  /** Every mention in the sections, with its negation flag. The sections should already be selected
    * (`Sentences.select`).
    */
  def mentions(sections: Dataset[LabelSection], trie: Broadcast[Trie])(implicit
      spark: SparkSession
  ): Dataset[LabelMention] = {
    import spark.implicits._
    sections.mapPartitions { rows =>
      val t = trie.value
      rows.flatMap(s => mentionsOf(s, t))
    }
  }

  /** The mentions of one section. Pure. */
  def mentionsOf(
      section: LabelSection,
      trie: Trie,
      rules: Seq[MatchRule] = Refinement.all
  ): Seq[LabelMention] =
    Sentences
      .sentencesOf(section)
      .flatMap(s => Matcher.matchSentence(trie, s, rules))
      .map(m =>
        LabelMention(
          setId = m.setId,
          version = m.version,
          loinc = m.loinc,
          term = m.term,
          sentenceIndex = m.sentenceIndex,
          passage = m.sentence,
          startOffset = m.sentenceStart,
          endOffset = m.sentenceEnd,
          matchStart = m.matchStart,
          matchEnd = m.matchEnd,
          negated =
            Negation.isNegated(m.sentence, m.matchStart - m.sentenceStart, m.matchEnd - m.sentenceStart)
        )
      )

  /** The order of preference: not negated first, then section priority, then the earliest sentence and match.
    * The remaining fields only make the order total, so that `better` does not depend on the order of rows.
    */
  def rank(m: LabelMention): (Boolean, Int, Int, Int, Int, Int, String, String) =
    (
      m.negated,
      Loinc.priority(m.loinc),
      m.startOffset,
      m.matchStart,
      m.matchEnd,
      m.sentenceIndex,
      m.loinc,
      m.passage
    )

  /** The preferred of two mentions of one term on one label version. Associative, commutative and idempotent.
    */
  def better(a: LabelMention, b: LabelMention): LabelMention =
    if (Ordering[(Boolean, Int, Int, Int, Int, Int, String, String)].lteq(rank(a), rank(b))) a else b

  /** One row per (`setId`, `version`, `term`). `negated` is true only when every mention is negated. */
  def choose(mentions: Dataset[LabelMention], extractorVersion: String)(implicit
      spark: SparkSession
  ): Dataset[LabeledReaction] = {
    import spark.implicits._
    mentions
      .groupByKey(m => (m.setId, m.version, m.term))
      .reduceGroups(better _)
      .map { case (_, m) =>
        LabeledReaction(
          m.setId,
          m.version,
          m.term,
          extractorVersion,
          m.loinc,
          m.passage,
          m.startOffset,
          m.endOffset,
          m.negated
        )
      }
  }
}
