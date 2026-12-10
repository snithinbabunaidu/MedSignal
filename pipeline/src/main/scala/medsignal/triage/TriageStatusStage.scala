package medsignal.triage

import java.sql.Connection

import scala.util.Using

import io.delta.tables.DeltaTable
import medsignal.common.{Cadence, Delta, RunContext, Settings, SparkSessions, Stage, StageResult, Tables}
import medsignal.publish.ServingDb
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, count}
import org.slf4j.LoggerFactory

/** Sets `triageStatus` of `results.Signal` to the latest decision of each signal. Runs on every run, after
  * `signals.signal` (which rebuilds the table with every status `open`) and after `labeltext.status`.
  *
  * Only the signals whose status differs are merged, and nothing is written when there are none, so a run
  * with no new decision adds no commit to `results.Signal`.
  */
final class TriageStatusStage extends Stage {

  import TriageStatusStage._

  val name: String = Name

  val cadences: Set[Cadence] = Cadence.all.toSet

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    if (!Delta.exists(SignalPath)) {
      log.info(s"$Name: results.Signal does not exist yet: nothing to set")
      StageResult(0L, 0L, 0L)
    } else {
      val signals = Delta.read[Signal](SignalPath)
      val decided = TriageStatus.latest(Delta.readOrEmpty[TriageDecision](TriageMergeStage.Path))
      val changed = TriageStatus.changed(signals, decided).persist()
      try {
        val n = changed.count()
        if (n > 0L) Delta.merge(changed, SignalPath, Seq("rxcui", "term"))
        log.info(s"$Name: triage status set on $n signals")
        StageResult(signals.count(), n, 0L)
      } finally {
        changed.unpersist()
        ()
      }
    }
  }
}

/** `sbt "pipeline/runMain medsignal.triage.TriageStatusStage"` prints what `docs/results/A4.md` reports about
  * the stored tables and the serving database. It changes nothing.
  */
object TriageStatusStage {

  val Name: String = "triage.status"

  def SignalPath: String = Tables.results("Signal")

  private val log = LoggerFactory.getLogger(classOf[TriageStatusStage])

  /** `SELECT <column>, COUNT(*) ... GROUP BY <column>` on a serving table, as `value=count` pairs. */
  private def servingCounts(connection: Connection, table: String, column: String): String =
    Using.resource(connection.createStatement()) { statement =>
      Using.resource(
        statement.executeQuery(s"SELECT $column, COUNT(*) FROM $table GROUP BY $column ORDER BY $column")
      ) { rows =>
        val pairs = Iterator
          .continually(rows)
          .takeWhile(_.next())
          .map(r => s"${r.getString(1)}=${r.getLong(2)}")
          .toList
        if (pairs.isEmpty) "no rows" else pairs.mkString(", ")
      }
    }

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal triage measurements")
    try {
      import spark.implicits._
      val signals = Delta.readOrEmpty[Signal](SignalPath)
      val decisions = Delta.readOrEmpty[TriageDecision](TriageMergeStage.Path)
      val latest = TriageStatus.latest(decisions).collect().toSeq.sortBy(d => (d.rxcui, d.term))
      val onSignal = signals
        .filter(col("triageStatus") =!= Signal.Open)
        .collect()
        .map(s => (s.rxcui, s.term) -> s)
        .toMap
      def counts(ds: Dataset[_], column: String): String =
        ds.groupBy(column)
          .agg(count("*").as("n"))
          .orderBy(column)
          .collect()
          .map(r => s"${r.getString(0)}=${r.getLong(1)}")
          .mkString(", ")
      val version =
        if (Delta.exists(SignalPath))
          DeltaTable.forPath(spark, SignalPath).history(1).select("version").as[Long].head().toString
        else "no table"
      val db = ServingDb.load(Settings.config)
      val serving = Using.resource(db.connect()) { connection =>
        val tables = ServingDb.tables(connection)
        Seq(
          "serving triage_event by decision: " +
            (if (tables(TriageEventReader.Table))
               servingCounts(connection, TriageEventReader.Table, "decision")
             else "no table"),
          "serving signal by triage_status: " +
            (if (tables("signal")) servingCounts(connection, "signal", "triage_status") else "no table")
        )
      }
      val lines = Seq(
        s"results.Signal rows: ${signals.count()}; Delta version: $version",
        s"results.Signal by triageStatus: ${counts(signals, "triageStatus")}",
        s"results.TriageDecision rows: ${decisions.count()}; by decision: ${counts(decisions, "decision")}",
        s"signals with a decision: ${latest.length}; of those without a status on results.Signal: " +
          s"${latest.count(d => !onSignal.contains((d.rxcui, d.term)))}",
        "latest decision per signal (first 20): rxcui | term | decision | user | decided at | on Signal"
      ) ++ latest.take(20).map { d =>
        val stored = onSignal.get((d.rxcui, d.term)).map(_.triageStatus).getOrElse("open or absent")
        s"  ${d.rxcui} | ${d.term} | ${d.decision} | ${d.user} | ${d.decidedAt} | $stored"
      } ++ serving
      println(lines.mkString("\n"))
    } finally spark.stop()
  }
}
