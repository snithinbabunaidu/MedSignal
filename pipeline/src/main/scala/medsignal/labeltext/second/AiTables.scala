package medsignal.labeltext.second

import java.sql.Timestamp

import medsignal.common.Tables

/** One reaction the model found on a reference label, quoted in the section word for word. Row of
  * `results.AiFinding`. `term` is the FAERS term as the model named it, before term groups.
  */
final case class AiFinding(
    setId: String,
    version: Int,
    loinc: String,
    term: String,
    negated: Boolean,
    passage: String,
    startOffset: Int,
    endOffset: Int,
    model: String,
    effort: String,
    promptVersion: Int,
    readAt: Timestamp
)

/** One searched section of a reference label and what the second reader has of it. Row of
  * `ops.ai_section_read`.
  *
  * @param status
  *   `read`, `failed` or `unread`
  * @param reason
  *   why it is `failed` or `unread`
  * @param quotesMissing
  *   claims dropped because their quote is not in the section
  * @param unknownNames
  *   names with a quote that is, but no FAERS term
  * @param costUsd
  *   what the answer cost when it was asked, which may have been in an earlier run
  * @param attempts
  *   requests for this section that failed without an answer
  */
final case class AiSectionRead(
    setId: String,
    version: Int,
    loinc: String,
    textHash: String,
    model: String,
    effort: String,
    promptVersion: Int,
    status: String,
    reason: Option[String],
    claims: Int,
    quotesMissing: Int,
    unknownNames: Seq[String],
    costUsd: Double,
    attempts: Int,
    readAt: Option[Timestamp],
    runId: String
)

object AiSectionRead {
  val Read: String = "read"
  val Failed: String = "failed"
  val Unread: String = "unread"
}

/** The model's own score on one checked set, from saved answers. Row of `ops.ai_score`, unique on (`model`,
  * `promptVersion`, `checkedSet`).
  */
final case class AiScore(
    model: String,
    promptVersion: Int,
    effort: String,
    checkedSet: String,
    checksum: String,
    labels: Int,
    precision: Double,
    recall: Double,
    quotesMissing: Int,
    scoredAt: Timestamp,
    runId: String
)

object AiTables {
  def findings: String = Tables.results("AiFinding")

  def reads: String = Tables.ops("ai_section_read")

  def scores: String = Tables.ops("ai_score")
}
