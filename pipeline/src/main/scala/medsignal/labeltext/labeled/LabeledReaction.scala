package medsignal.labeltext.labeled

/** One reaction term found on one label version by one extractor version. Row of `results.LabeledReaction`,
  * unique on (`setId`, `version`, `term`, `extractorVersion`).
  *
  * @param passage
  *   the sentence of the chosen mention
  * @param startOffset
  *   start of `passage` in the section text, so that `sectionText.substring(startOffset, endOffset) ==
  *   passage`
  * @param negated
  *   every mention of the term on this label version is negated
  */
final case class LabeledReaction(
    setId: String,
    version: Int,
    term: String,
    extractorVersion: String,
    loinc: String,
    passage: String,
    startOffset: Int,
    endOffset: Int,
    negated: Boolean
)

/** One mention with its negation flag. Offsets are into the section text: the sentence (`startOffset`,
  * `endOffset`) and the matched words (`matchStart`, `matchEnd`). The latter are not stored in
  * `LabeledReaction`.
  */
final case class LabelMention(
    setId: String,
    version: Int,
    loinc: String,
    term: String,
    sentenceIndex: Int,
    passage: String,
    startOffset: Int,
    endOffset: Int,
    matchStart: Int,
    matchEnd: Int,
    negated: Boolean
)
