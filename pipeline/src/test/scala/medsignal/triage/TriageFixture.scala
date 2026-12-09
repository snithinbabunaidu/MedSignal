package medsignal.triage

import java.nio.file.{Files, Path, Paths}
import java.sql.Timestamp
import java.util.Comparator

import scala.util.Using

import io.delta.tables.DeltaTable
import medsignal.common.{Delta, Reject, SparkTestSession, Tables}
import medsignal.publish.ServingDb
import medsignal.signals.signal.Signal
import org.apache.spark.sql.Encoders
import org.scalatest.Suite

/** What the triage tests share: a serving database in memory holding `A4/triage_event.sql`, and the three
  * open signals of `A4/signals.json`.
  */
trait TriageFixture extends SparkTestSession { self: Suite =>

  import spark.implicits._

  /** A database in memory that lives until the test JVM ends; each test names its own. */
  def database(name: String): ServingDb =
    ServingDb(s"jdbc:h2:mem:$name;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "")

  def execute(db: ServingDb, statements: String*): Unit =
    Using.resource(db.connect())(connection => statements.foreach(ServingDb.execute(connection, _)))

  /** A database with the `triage_event` table and the four events of the fixture. */
  def databaseWithEvents(name: String): ServingDb = {
    val db = database(name)
    val script = new String(Files.readAllBytes(Paths.get(resource("A4/triage_event.sql"))), "UTF-8")
    execute(db, script.split(';').map(_.trim).filter(_.nonEmpty).toSeq: _*)
    db
  }

  /** The three signals of the fixture, every one `open`. */
  def fixtureSignals: Seq[Signal] =
    spark.read
      .schema(Encoders.product[Signal].schema)
      .json(resource("A4/signals.json"))
      .as[Signal]
      .collect()
      .toSeq
      .sortBy(_.rxcui)

  /** Replaces `results.Signal`, the way `signals.signal` does. */
  def writeSignals(signals: Seq[Signal]): Unit = Delta.overwrite(signals.toDS(), TriageStatusStage.SignalPath)

  def storedSignals: Seq[Signal] =
    Delta.read[Signal](TriageStatusStage.SignalPath).collect().toSeq.sortBy(s => (s.rxcui, s.term))

  def statuses: Map[(String, String), String] =
    storedSignals.map(s => (s.rxcui, s.term) -> s.triageStatus).toMap

  def storedDecisions: Seq[TriageDecision] =
    Delta.readOrEmpty[TriageDecision](TriageMergeStage.Path).collect().toSeq.sortBy(_.eventId)

  def storedRejects: Seq[Reject] = Delta.readOrEmpty[Reject](Tables.ops("rejects")).collect().toSeq

  def decision(eventId: String, rxcui: String, term: String, what: String, at: String): TriageDecision =
    TriageDecision(eventId, rxcui, term, what, None, "nb", Timestamp.valueOf(at))

  def writeDecisions(decisions: Seq[TriageDecision]): Unit =
    Delta.overwrite(decisions.toDS(), TriageMergeStage.Path)

  /** The newest commit of the Delta table at `path`. */
  def tableVersion(path: String): Long =
    DeltaTable.forPath(spark, path).history(1).select("version").as[Long].head()

  /** Removes a table's folder, as if it had never been written. */
  def dropTable(path: String): Unit = {
    val folder: Path = Paths.get(path)
    if (Files.exists(folder))
      Using.resource(Files.walk(folder))(
        _.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.delete(p))
      )
  }

  /** Every test starts without result tables and without rejects. */
  def dropTables(): Unit =
    Seq(TriageStatusStage.SignalPath, TriageMergeStage.Path, Tables.ops("rejects")).foreach(dropTable)
}
