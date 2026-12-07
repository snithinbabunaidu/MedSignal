package medsignal.changes

import java.sql.Date

import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, max, struct}

/** The five comparisons of two table states. Each takes the state before and after and returns events with
  * the given `runDate`. A row that disappears produces no event.
  */
object ChangeRules {

  /** `rxcui|term`, the object key of a signal. */
  def signalKey(rxcui: String, term: String): String = s"$rxcui|$term"

  /** The score as text, three decimals, independent of the default locale. */
  def formatScore(score: Double): String = String.format(java.util.Locale.ROOT, "%.3f", Double.box(score))

  def isClosed(status: String, closed: Set[String]): Boolean =
    Option(status).exists(s => closed.contains(s.trim.toLowerCase))

  def newSignals(before: Dataset[SignalState], after: Dataset[SignalState], runDate: Date)(implicit
      spark: SparkSession
  ): Dataset[ChangeEvent] = {
    import spark.implicits._
    after
      .join(before.select("rxcui", "term"), Seq("rxcui", "term"), "left_anti")
      .as[SignalState]
      .map(s =>
        ChangeEvent(
          runDate,
          ChangeEvent.NewSignal,
          signalKey(s.rxcui, s.term),
          Some(s.rxcui),
          None,
          Some(formatScore(s.score))
        )
      )
  }

  def signalsLabeled(before: Dataset[SignalState], after: Dataset[SignalState], runDate: Date)(implicit
      spark: SparkSession
  ): Dataset[ChangeEvent] = {
    import spark.implicits._
    val Unlabeled = "unlabeled"
    val Labeled = "labeled"
    after
      .filter(col("labeledStatus") === Labeled)
      .select("rxcui", "term")
      .join(
        before.filter(col("labeledStatus") === Unlabeled).select("rxcui", "term"),
        Seq("rxcui", "term")
      )
      .as[(String, String)]
      .map { case (rxcui, term) =>
        ChangeEvent(
          runDate,
          ChangeEvent.SignalLabeled,
          signalKey(rxcui, term),
          Some(rxcui),
          Some(Unlabeled),
          Some(Labeled)
        )
      }
  }

  /** A reference `setId` whose highest version grew. The `setId` must have existed before; whether it was a
    * reference label before does not matter.
    */
  def labelsUpdated(before: Dataset[LabelState], after: Dataset[LabelState], runDate: Date)(implicit
      spark: SparkSession
  ): Dataset[ChangeEvent] = {
    import spark.implicits._
    val referenceNow = after.filter(col("isReference")).select("setId").distinct()
    // the highest version now, with the rxcui of that version
    val now = after
      .join(referenceNow, "setId")
      .groupBy("setId")
      .agg(max(struct(col("version"), col("rxcui"))).as("top"))
      .select(col("setId"), col("top.version").as("versionNow"), col("top.rxcui").as("rxcui"))
    val previously = before.groupBy("setId").agg(max("version").as("versionBefore"))
    now
      .join(previously, "setId")
      .filter(col("versionNow") > col("versionBefore"))
      .select("setId", "rxcui", "versionBefore", "versionNow")
      .as[(String, String, Int, Int)]
      .map { case (setId, rxcui, versionBefore, versionNow) =>
        ChangeEvent(
          runDate,
          ChangeEvent.LabelUpdated,
          setId,
          Option(rxcui),
          Some(versionBefore.toString),
          Some(versionNow.toString)
        )
      }
  }

  /** A recall seen for the first time and not closed. One that first appears closed is not an event. */
  def recallsOpened(
      before: Dataset[RecallState],
      after: Dataset[RecallState],
      closed: Set[String],
      runDate: Date
  )(implicit spark: SparkSession): Dataset[ChangeEvent] = {
    import spark.implicits._
    val closedNow = closed
    after
      .join(before.select("recallNumber"), Seq("recallNumber"), "left_anti")
      .as[RecallState]
      .filter(r => !isClosed(r.status, closedNow))
      .map(r =>
        ChangeEvent(runDate, ChangeEvent.RecallOpened, r.recallNumber, r.rxcui, None, Option(r.status))
      )
  }

  /** A recall present in both states that was not closed before and is closed now. */
  def recallsClosed(
      before: Dataset[RecallState],
      after: Dataset[RecallState],
      closed: Set[String],
      runDate: Date
  )(implicit spark: SparkSession): Dataset[ChangeEvent] = {
    import spark.implicits._
    val closedNow = closed
    after
      .joinWith(before, after("recallNumber") === before("recallNumber"))
      .filter { case (now, then) => !isClosed(then.status, closedNow) && isClosed(now.status, closedNow) }
      .map { case (now, then) =>
        ChangeEvent(
          runDate,
          ChangeEvent.RecallClosed,
          now.recallNumber,
          now.rxcui.orElse(then.rxcui),
          Option(then.status),
          Option(now.status)
        )
      }
  }

  /** The five rules together. */
  def all(
      signals: (Dataset[SignalState], Dataset[SignalState]),
      labels: (Dataset[LabelState], Dataset[LabelState]),
      recalls: (Dataset[RecallState], Dataset[RecallState]),
      closed: Set[String],
      runDate: Date
  )(implicit spark: SparkSession): Dataset[ChangeEvent] =
    newSignals(signals._1, signals._2, runDate)
      .union(signalsLabeled(signals._1, signals._2, runDate))
      .union(labelsUpdated(labels._1, labels._2, runDate))
      .union(recallsOpened(recalls._1, recalls._2, closed, runDate))
      .union(recallsClosed(recalls._1, recalls._2, closed, runDate))
}
