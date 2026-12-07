package medsignal.changes

import java.sql.Date
import java.time.LocalDate
import java.time.format.DateTimeFormatter

import scala.jdk.CollectionConverters._
import scala.util.Try

import medsignal.common.{Cadence, Delta, RunContext, Settings, Stage, StageResult, Tables}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.col
import org.slf4j.LoggerFactory

/** Compares signals, labels and recalls with their state at the end of the previous run of this stage and
  * appends one `ChangeEvent` per difference to `results.ChangeEvent`. The first run only stores the state.
  */
final class ChangeEventStage(state: PreviousState) extends Stage {

  def this() = this(SnapshotState)

  val name: String = "changes.events"
  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Weekly, Cadence.Quarterly, Cadence.Full)

  private val log = LoggerFactory.getLogger(getClass)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val signals = ChangeEventStage.signalsNow
    val labels = ChangeEventStage.labelsNow
    val recalls = ChangeEventStage.recallsNow
    val compared = signals.count() + labels.count() + recalls.count()

    val previous = for {
      s <- state.before[SignalState](ChangeEventStage.SignalTable)
      l <- state.before[LabelState](ChangeEventStage.LabelTable)
      r <- state.before[RecallState](ChangeEventStage.RecallTable)
    } yield (s, l, r)

    previous match {
      case None =>
        log.info(s"$name: no previous state, storing the current one; no events on a first run")
        remember(signals, labels, recalls)
        StageResult(compared, 0L, 0L)
      case Some((signalsBefore, labelsBefore, recallsBefore)) =>
        val runDate = ChangeEventStage.runDate(ctx.runId)
        val events = ChangeRules
          .all(
            (signalsBefore, signals),
            (labelsBefore, labels),
            (recallsBefore, recalls),
            ChangeEventStage.closedStatuses,
            runDate
          )
        val fresh = ChangeEventStage.unseen(events).localCheckpoint(eager = true)
        val appended = fresh.count()
        if (appended > 0L) Delta.append(fresh, ChangeEventStage.path)
        remember(signals, labels, recalls)
        StageResult(compared, appended, 0L)
    }
  }

  private def remember(
      signals: Dataset[SignalState],
      labels: Dataset[LabelState],
      recalls: Dataset[RecallState]
  ): Unit = {
    state.remember(ChangeEventStage.SignalTable, signals)
    state.remember(ChangeEventStage.LabelTable, labels)
    state.remember(ChangeEventStage.RecallTable, recalls)
  }
}

object ChangeEventStage {

  val SignalTable: String = "signal"
  val LabelTable: String = "label"
  val RecallTable: String = "recall"

  def path: String = Tables.results("ChangeEvent")

  /** `results.Label` when it exists, else `clean.label_version`. */
  def labelSource: String =
    if (Delta.exists(Tables.results("Label"))) Tables.results("Label") else Tables.clean("label_version")

  /** `results.Recall` when it exists, else `clean.recall`. */
  def recallSource: String =
    if (Delta.exists(Tables.results("Recall"))) Tables.results("Recall") else Tables.clean("recall")

  def signalsNow(implicit spark: SparkSession): Dataset[SignalState] = {
    import spark.implicits._
    Delta
      .readOrEmpty[SignalState](Tables.results("Signal"))
      .select("rxcui", "term", "score", "labeledStatus")
      .as[SignalState]
  }

  def labelsNow(implicit spark: SparkSession): Dataset[LabelState] = {
    import spark.implicits._
    Delta
      .readOrEmpty[LabelState](labelSource)
      .select("setId", "version", "rxcui", "isReference")
      .as[LabelState]
  }

  def recallsNow(implicit spark: SparkSession): Dataset[RecallState] = {
    import spark.implicits._
    Delta.readOrEmpty[RecallState](recallSource).select("recallNumber", "rxcui", "status").as[RecallState]
  }

  /** `medsignal.changes.closedStatuses`, lower-cased. */
  def closedStatuses: Set[String] = {
    val key = "medsignal.changes.closedStatuses"
    val config = Settings.config
    val listed =
      if (config.hasPath(key)) config.getStringList(key).asScala.toSeq else Seq("Terminated", "Completed")
    listed.map(_.trim.toLowerCase).toSet
  }

  private val RunIdDate = DateTimeFormatter.ofPattern("yyyyMMdd")

  /** The UTC date at the start of a run id (`yyyyMMdd-HHmmss-xxxxxx`); today's UTC date for any other id. */
  def runDate(runId: String): Date =
    Date.valueOf(
      Try(LocalDate.parse(runId.take(8), RunIdDate)).getOrElse(LocalDate.now(java.time.ZoneOffset.UTC))
    )

  /** Events whose (`runDate`, `kind`, `objectKey`) is not in the table yet. */
  def unseen(events: Dataset[ChangeEvent])(implicit spark: SparkSession): Dataset[ChangeEvent] = {
    import spark.implicits._
    val stored = Delta.readOrEmpty[ChangeEvent](path).select(ChangeEvent.Keys.map(col): _*)
    events.dropDuplicates(ChangeEvent.Keys).join(stored, ChangeEvent.Keys, "left_anti").as[ChangeEvent]
  }
}
