package medsignal.labeltext.second

import java.sql.Timestamp

import medsignal.labeltext.labeled.{LabeledReaction, ReferenceLabelRef}
import medsignal.labeltext.sentences.Loinc
import medsignal.signals.group.TermGroups

/** What the second reader and the rules say about one drug and term, where either finds it on the reference
  * label.
  */
final case class AiPair(
    rxcui: String,
    term: String,
    setId: String,
    version: Int,
    loinc: String,
    negated: Boolean,
    passage: String,
    startOffset: Int,
    endOffset: Int,
    comparison: String,
    model: String,
    promptVersion: Int,
    readAt: Timestamp
)

/** The second reader against the rules, label by label. Pure.
  *
  *   - `ai_only`: the model quotes the term and the rules have nothing of it. With `negated`, the model only
  *     found it denied.
  *   - `both`: both have it, with the same negation.
  *   - `negation_differs`: both have it, one plain and one denied. The passage is the model's.
  *   - `rules_only`: the rules have it as a reaction, and the model read that same section and did not find
  *     it. The passage is the rules'.
  *
  * Terms are compared by term group, as `labeltext.status` compares them with signals. A disagreement that
  * comes only from a section the model has not read is not one, and gives no row.
  */
object AiComparison {

  val AiOnly: String = "ai_only"
  val Both: String = "both"
  val RulesOnly: String = "rules_only"
  val NegationDiffers: String = "negation_differs"

  /** @param findings
    *   of any label version and terms before grouping
    * @param rules
    *   the extracted rows of the current extractor version, already grouped (`TermGroups.labeled`)
    * @param reads
    *   the sections of `results.AiSectionRead`
    * @param extracted
    *   the (`setId`, `version`) pairs the rules have read; another label has nothing to compare with
    */
  def pairs(
      refs: Seq[ReferenceLabelRef],
      findings: Seq[AiFinding],
      rules: Seq[LabeledReaction],
      reads: Seq[AiSectionRead],
      groups: TermGroups,
      extracted: Set[(String, Int)]
  ): Seq[AiPair] = {
    val found = findings
      .groupBy(f => (f.setId, f.version))
      .view
      .mapValues(
        _.groupBy(f => groups.of(f.term)).view
          .mapValues(_.minBy(f => (f.negated, Loinc.priority(f.loinc), f.startOffset, f.term)))
          .toMap
      )
      .toMap
    val ruled =
      rules.groupBy(r => (r.setId, r.version)).view.mapValues(_.map(r => r.term -> r).toMap).toMap
    val read = reads
      .filter(_.status == AiSectionRead.Read)
      .map(r => (r.setId, r.version, r.loinc) -> r)
      .toMap

    refs.filter(ref => extracted.contains((ref.setId, ref.version))).flatMap { ref =>
      val label = (ref.setId, ref.version)
      val ai = found.getOrElse(label, Map.empty[String, AiFinding])
      val byRules = ruled.getOrElse(label, Map.empty[String, LabeledReaction])

      def sectionOf(r: LabeledReaction) = read.get((ref.setId, ref.version, r.loinc))

      def pair(term: String, f: AiFinding, comparison: String) =
        AiPair(
          ref.rxcui,
          term,
          ref.setId,
          ref.version,
          f.loinc,
          f.negated,
          f.passage,
          f.startOffset,
          f.endOffset,
          comparison,
          f.model,
          f.promptVersion,
          f.readAt
        )

      (ai.keySet ++ byRules.keySet).toSeq.sorted.flatMap { term =>
        (ai.get(term), byRules.get(term)) match {
          case (Some(f), None)                              => Some(pair(term, f, AiOnly))
          case (Some(f), Some(r)) if f.negated == r.negated => Some(pair(term, f, Both))
          // a denial by the model says nothing against a section it has not read
          case (Some(f), Some(r)) if !f.negated || sectionOf(r).isDefined =>
            Some(pair(term, f, NegationDiffers))
          case (None, Some(r)) if !r.negated =>
            sectionOf(r).flatMap(s =>
              s.readAt.map(at =>
                AiPair(
                  ref.rxcui,
                  term,
                  ref.setId,
                  ref.version,
                  r.loinc,
                  r.negated,
                  r.passage,
                  r.startOffset,
                  r.endOffset,
                  RulesOnly,
                  s.model,
                  s.promptVersion,
                  at
                )
              )
            )
          case _ => None
        }
      }
    }
  }
}
