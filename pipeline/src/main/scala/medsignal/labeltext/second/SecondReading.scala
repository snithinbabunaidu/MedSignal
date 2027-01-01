package medsignal.labeltext.second

import java.time.Instant

import scala.util.{Failure, Success, Try}
import scala.util.control.NonFatal

import medsignal.raw.labels.LabelSection

/** How far one run gets with a list of sections. A saved answer is always used. A section without one is
  * asked only while requests are allowed, and no failure of a section leaves this object as an exception.
  */
object SecondReading {

  /** One section after the run.
    *
    * @param reading
    *   what the answer gave, when there is one
    * @param asked
    *   an answer arrived in this run
    */
  final case class Section(
      section: LabelSection,
      status: String,
      reason: Option[String],
      attempts: Int,
      reading: Option[SectionReading],
      readAt: Option[Instant],
      asked: Boolean
  )

  /** What earlier runs left of a section without an answer: failed requests and the last reason. */
  final case class Earlier(attempts: Int, reason: Option[String])

  val CallsOff: String = "calls are off"
  val NoKey: String = "no API key"
  val BudgetReached: String = "budget reached"
  val CallsFailing: String = "requests are failing"
  val NoLedger: String = "the spend ledger cannot be read"
  val GivenUp: String = "given up: "

  /** @param off
    *   why nothing may be sent at all, if so
    * @param earlier
    *   failed requests of earlier runs
    */
  def run(
      sections: Seq[LabelSection],
      reader: SecondReader,
      off: Option[String],
      earlier: LabelSection => Option[Earlier],
      maxAttempts: Int,
      maxFailuresInARow: Int
  ): Seq[Section] = {
    // an answer that cannot be opened counts as saved: it is reported, and nothing is paid for it again
    val (saved, pending) = sections.partition(s => Try(reader.isCached(s)).getOrElse(true))
    val ordered = pending
      .map(s => s -> earlier(s).getOrElse(Earlier(0, None)))
      // the sections that failed least come first, so that one bad section cannot hold up the rest
      .sortBy { case (s, before) => (before.attempts, s.setId, s.version, s.loinc) }

    final case class State(done: Vector[Section], stopped: Option[String], failuresInARow: Int)

    val sent = ordered.foldLeft(State(Vector.empty, off, 0)) { case (state, (s, before)) =>
      def leftAs(status: String, reason: String, attempts: Int) =
        Section(s, status, Some(reason), attempts, None, None, asked = false)

      if (before.attempts >= maxAttempts)
        state.copy(done = state.done :+ leftAs(AiSectionRead.Failed, givenUp(before), before.attempts))
      else
        state.stopped match {
          case Some(why) =>
            val kept =
              if (before.attempts > 0)
                leftAs(AiSectionRead.Failed, before.reason.getOrElse(why), before.attempts)
              else leftAs(AiSectionRead.Unread, why, 0)
            state.copy(done = state.done :+ kept)
          case None =>
            try {
              val answered = answer(s, reader, before.attempts).copy(asked = true)
              State(state.done :+ answered, None, 0)
            } catch {
              case _: OverBudget =>
                state.copy(
                  done = state.done :+ leftAs(AiSectionRead.Unread, BudgetReached, before.attempts),
                  stopped = Some(BudgetReached)
                )
              case NonFatal(e) =>
                val inARow = state.failuresInARow + 1
                State(
                  state.done :+ leftAs(AiSectionRead.Failed, describe(e), before.attempts + 1),
                  if (inARow >= maxFailuresInARow) Some(CallsFailing) else None,
                  inARow
                )
            }
        }
    }

    val fromCache = saved.map { s =>
      val attempts = earlier(s).fold(0)(_.attempts)
      Try(answer(s, reader, attempts)) match {
        case Success(section) => section
        case Failure(e)       =>
          Section(
            s,
            AiSectionRead.Failed,
            Some(s"saved answer unreadable: ${describe(e)}"),
            attempts,
            None,
            None,
            asked = false
          )
      }
    }

    (fromCache ++ sent.done).sortBy(r => (r.section.setId, r.section.version, r.section.loinc))
  }

  /** The last failure, marked once however many runs repeat it. */
  private def givenUp(before: Earlier): String = {
    val last = before.reason.getOrElse("")
    if (last.startsWith(GivenUp)) last else s"$GivenUp$last"
  }

  /** Reads a section, from the cache when the answer is there. */
  private def answer(s: LabelSection, reader: SecondReader, attempts: Int): Section = {
    val reading = reader.read(s)
    val status = if (reading.failure.isDefined) AiSectionRead.Failed else AiSectionRead.Read
    Section(s, status, reading.failure, attempts, Some(reading), reader.readAt(s), asked = false)
  }

  def describe(e: Throwable): String = {
    val message = Option(e.getMessage).map(_.replaceAll("\\s+", " ").trim.take(200)).filter(_.nonEmpty)
    (e.getClass.getSimpleName +: message.toSeq).mkString(": ")
  }
}
