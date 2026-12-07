package medsignal.changes

import java.sql.Date

/** One difference between the state at the end of the previous run and now. Row of `results.ChangeEvent`,
  * keyed by (`runDate`, `kind`, `objectKey`).
  */
final case class ChangeEvent(
    runDate: Date,
    kind: String,
    objectKey: String,
    rxcui: Option[String],
    before: Option[String],
    after: Option[String]
)

object ChangeEvent {
  val NewSignal: String = "new_signal"
  val SignalLabeled: String = "signal_labeled"
  val LabelUpdated: String = "label_updated"
  val RecallOpened: String = "recall_opened"
  val RecallClosed: String = "recall_closed"

  val kinds: Seq[String] = Seq(NewSignal, SignalLabeled, LabelUpdated, RecallOpened, RecallClosed)

  val Keys: Seq[String] = Seq("runDate", "kind", "objectKey")
}

/** The columns of `results.Signal` the rules compare. */
final case class SignalState(rxcui: String, term: String, score: Double, labeledStatus: String)

/** The columns of a label table the rules compare. */
final case class LabelState(setId: String, version: Int, rxcui: String, isReference: Boolean)

/** The columns of a recall table the rules compare. */
final case class RecallState(recallNumber: String, rxcui: Option[String], status: String)
