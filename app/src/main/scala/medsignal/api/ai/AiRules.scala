package medsignal.api.ai

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import io.circe.Codec
import medsignal.api.SignalRow

/** What the AI reader says about one drug and reaction, as the pipeline published it. `passage` is the text
  * the reading is judged on: the AI's quote, or the rules' passage where only the rules found the reaction.
  * The offsets are the passage's positions in the label section.
  */
final case class Finding(
    rxcui: String,
    term: String,
    setId: String,
    version: Int,
    loinc: Option[String],
    negated: Option[Boolean],
    passage: Option[String],
    startOffset: Option[Int],
    endOffset: Option[Int],
    comparison: String,
    model: String,
    promptVersion: Int,
    readAt: Option[String]
) derives Codec.AsObject

/** How much of one drug's reference label the AI has read. */
final case class LabelRead(
    rxcui: String,
    setId: String,
    version: Int,
    sectionsTotal: Int,
    sectionsRead: Int,
    sectionsFailed: Int,
    claims: Int,
    quotesMissing: Int,
    model: Option[String],
    promptVersion: Option[Int],
    readAt: Option[String]
) derives Codec.AsObject

/** One recorded decision, with the label version and quote it was made on. */
final case class ReviewDecision(
    rxcui: String,
    term: String,
    decision: String,
    note: Option[String],
    user: String,
    decidedAt: String,
    setId: String,
    version: Int,
    passage: Option[String],
    startOffset: Option[Int],
    endOffset: Option[Int]
) derives Codec.AsObject

/** A finding as the drug page shows it. `key` names the version and quote shown; a decision sends it back.
  * `standing` is the newest decision that covers them, and `history` every decision on the pair, newest
  * first.
  */
final case class FindingView(
    finding: Finding,
    key: String,
    needsCheck: Boolean,
    standing: Option[ReviewDecision],
    history: List[ReviewDecision]
) derives Codec.AsObject

/** `state` is `none`, `part` or `full`. */
final case class LabelReadView(read: LabelRead, state: String) derives Codec.AsObject

/** `available` is false while no AI reading is published; the pages then show nothing about the AI. */
final case class DrugReading(available: Boolean, label: Option[LabelReadView], findings: List[FindingView])
    derives Codec.AsObject

final case class WaitingSignal(row: SignalRow, comparison: String) derives Codec.AsObject

final case class DecidedSignal(rxcui: String, term: String, decision: String, user: String, decidedAt: String)
    derives Codec.AsObject

/** The signals where the AI and the rules differ: those nobody has decided, in rank order, and the rest. */
final case class ReviewList(available: Boolean, waiting: List[WaitingSignal], decided: List[DecidedSignal])
    derives Codec.AsObject

final case class ReadingSummary(
    labels: Int,
    full: Int,
    partly: Int,
    unread: Int,
    sectionsTotal: Long,
    sectionsRead: Long,
    sectionsFailed: Long,
    claims: Long,
    quotesMissing: Long,
    models: List[String],
    lastReadAt: Option[String]
) derives Codec.AsObject

/** One score of the AI reader on a checked set. */
final case class AiScore(
    model: String,
    promptVersion: Int,
    checkedSet: String,
    labels: Option[Int],
    precision: Option[Double],
    recall: Option[Double],
    quotesMissing: Option[Int],
    scoredAt: Option[String]
) derives Codec.AsObject

final case class ReadingHealth(available: Boolean, summary: ReadingSummary, scores: List[AiScore])
    derives Codec.AsObject

final case class DecisionRequest(
    rxcui: String,
    term: String,
    decision: String,
    note: Option[String],
    key: String
) derives Codec.AsObject

/** The rules of the AI reading. Pure. The AI never changes a signal: a person decides, and the decision is
  * only recorded.
  */
object AiRules:

  /** The two answers to "does the label state this reaction?": `confirm` is yes, `reject` is no. */
  val Decisions: Set[String] = Set("confirm", "reject")

  val NoteLimit: Int = 2000

  /** Only when the rules and the AI agree is there nothing to decide. A comparison this app does not know is
    * treated as a difference, so that it is looked at.
    */
  def disagrees(comparison: String): Boolean = comparison != "both"

  /** A decision covers one label version and one quote. Anything else needs a new one. */
  def covers(decision: ReviewDecision, finding: Finding): Boolean =
    decision.rxcui == finding.rxcui && decision.term == finding.term && decision.setId == finding.setId &&
      decision.version == finding.version && decision.passage == finding.passage &&
      decision.startOffset == finding.startOffset && decision.endOffset == finding.endOffset

  /** The decision in force: the newest that covers the finding. `history` is newest first. */
  def standing(finding: Finding, history: List[ReviewDecision]): Option[ReviewDecision] =
    history.find(covers(_, finding))

  def needsCheck(finding: Finding, history: List[ReviewDecision]): Boolean =
    disagrees(finding.comparison) && standing(finding, history).isEmpty

  /** The mark of a signal nobody has decided. */
  val Waiting: String = "waiting"

  /** What a list says beside a signal: none where the two agree, else `waiting` or the decision in force. */
  def mark(finding: Finding, history: List[ReviewDecision]): Option[String] =
    Option.when(disagrees(finding.comparison))(standing(finding, history).fold(Waiting)(_.decision))

  /** True when the AI says the label does state the reaction. A denial is not that, and neither is a passage
    * only the rules found.
    */
  def saysOnLabel(finding: Finding): Boolean =
    finding.comparison != "rules_only" && !finding.negated.contains(true)

  /** Names the label version and quote of a finding. */
  def key(finding: Finding): String =
    val parts = List(
      finding.setId,
      finding.version.toString,
      finding.startOffset.fold("")(_.toString),
      finding.endOffset.fold("")(_.toString),
      finding.passage.getOrElse("")
    )
    MessageDigest
      .getInstance("SHA-256")
      .digest(parts.mkString("\u0000").getBytes(StandardCharsets.UTF_8))
      .map(b => f"$b%02x")
      .mkString

  def view(finding: Finding, history: List[ReviewDecision]): FindingView =
    FindingView(finding, key(finding), needsCheck(finding, history), standing(finding, history), history)

  def state(read: LabelRead): String =
    if read.sectionsRead <= 0 then "none"
    else if read.sectionsRead < read.sectionsTotal || read.sectionsFailed > 0 then "part"
    else "full"

  def summary(reads: List[LabelRead]): ReadingSummary =
    val states = reads.map(state)
    ReadingSummary(
      reads.size,
      states.count(_ == "full"),
      states.count(_ == "part"),
      states.count(_ == "none"),
      reads.map(_.sectionsTotal.toLong).sum,
      reads.map(_.sectionsRead.toLong).sum,
      reads.map(_.sectionsFailed.toLong).sum,
      reads.map(_.claims.toLong).sum,
      reads.map(_.quotesMissing.toLong).sum,
      reads
        .filter(state(_) != "none")
        .flatMap(r => r.model.map(m => r.promptVersion.fold(m)(v => s"$m, prompt version $v")))
        .distinct
        .sorted,
      reads.flatMap(_.readAt).maxOption
    )

  /** The request tidied, or why it is refused. */
  def validate(request: DecisionRequest): Either[String, DecisionRequest] =
    val note = request.note.map(_.trim).filter(_.nonEmpty)
    if !Decisions.contains(request.decision) then Left("decision must be confirm or reject")
    else if request.rxcui.trim.isEmpty || request.term.trim.isEmpty then
      Left("rxcui and term must not be blank")
    else if request.key.trim.isEmpty then Left("key must not be blank")
    else if note.exists(_.length > NoteLimit) then Left(s"the note must be at most $NoteLimit characters")
    else
      Right(
        request.copy(
          rxcui = request.rxcui.trim,
          term = request.term.trim.toUpperCase,
          note = note,
          key = request.key.trim
        )
      )
