package medsignal.triage

import java.util.Locale

import medsignal.signals.signal.Signal
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{broadcast, col, row_number}

/** The rules of triage: which decisions exist, which event is usable, and which decision a signal carries. */
object TriageStatus {

  val Decisions: Set[String] = Set("review", "escalate", "dismiss")

  /** The event with its texts trimmed, the term upper-cased and the decision lower-cased, or every reason it
    * cannot be used, joined with "; ". A column the database left empty counts as blank.
    */
  def validate(d: TriageDecision): Either[String, TriageDecision] = {
    def text(s: String): String = Option(s).map(_.trim).getOrElse("")
    val eventId = text(d.eventId)
    val rxcui = text(d.rxcui)
    val term = text(d.term).toUpperCase(Locale.ROOT)
    val decision = text(d.decision).toLowerCase(Locale.ROOT)
    val problems = Seq(
      Option.when(eventId.isEmpty)("blank event id"),
      Option.when(rxcui.isEmpty)("blank rxcui"),
      Option.when(term.isEmpty)("blank term"),
      Option.when(!Decisions(decision))(
        s"unknown decision '${text(d.decision)}' (expected one of ${Decisions.toSeq.sorted.mkString(", ")})"
      ),
      Option.when(Option(d.decidedAt).isEmpty)("no decision time")
    ).flatten
    if (problems.nonEmpty) Left(problems.mkString("; "))
    else
      Right(
        d.copy(
          eventId = eventId,
          rxcui = rxcui,
          term = term,
          decision = decision,
          note = Option(d.note).flatten.map(_.trim).filter(_.nonEmpty),
          user = text(d.user)
        )
      )
  }

  /** The event as it was read, for the `raw` column of a reject. */
  def describe(d: TriageDecision): String =
    Seq(
      Option(d.eventId),
      Option(d.rxcui),
      Option(d.term),
      Option(d.decision),
      Option(d.note).flatten,
      Option(d.user),
      Option(d.decidedAt).map(_.toString)
    ).map(_.getOrElse("")).mkString("|")

  /** One row per (`rxcui`, `term`): the decision made last. Two decisions made at the same moment are settled
    * by the greater `eventId`.
    */
  def latest(ds: Dataset[TriageDecision]): Dataset[TriageDecision] = {
    import ds.sparkSession.implicits._
    val newestFirst = Window.partitionBy("rxcui", "term").orderBy(col("decidedAt").desc, col("eventId").desc)
    ds.withColumn("position", row_number().over(newestFirst))
      .filter(col("position") === 1)
      .drop("position")
      .as[TriageDecision]
  }

  /** The signals whose `triageStatus` differs from their decision in `decided` (`open` without one), with the
    * status they should have. `decided` holds one row per signal, as `latest` returns it. A decision for a
    * pair that is not a signal has no effect.
    */
  def changed(signals: Dataset[Signal], decided: Dataset[TriageDecision]): Dataset[Signal] = {
    import signals.sparkSession.implicits._
    val s = signals.as("s")
    val d = broadcast(decided).as("d")
    s.joinWith(d, col("s.rxcui") === col("d.rxcui") && col("s.term") === col("d.term"), "left")
      .flatMap { case (signal, decision) =>
        // a left join leaves the right side empty for a signal nobody decided on
        val status = Option(decision).map(_.decision).getOrElse(Signal.Open)
        if (status == signal.triageStatus) None else Some(signal.copy(triageStatus = status))
      }
  }
}
