package medsignal.changes

import medsignal.clean.labels.LabelVersion
import medsignal.clean.recalls.RecallClean
import medsignal.common.{Delta, RunContext, SparkTestSession, StageResult, Tables}
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{Dataset, Encoder, Encoders}
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ChangeEventStageSpec
    extends AnyFlatSpec
    with should.Matchers
    with SparkTestSession
    with BeforeAndAfterEach {

  import spark.implicits._

  private def fixture[T <: Product: Encoder: scala.reflect.runtime.universe.TypeTag](
      path: String
  ): Dataset[T] =
    spark.read.schema(Encoders.product[T].schema).json(resource(path)).as[T]

  /** Puts the day's three tables where the stage reads them. */
  private def load(day: String): Unit = {
    Delta.overwrite(fixture[Signal](s"C4/$day/signal.jsonl"), Tables.results("Signal"))
    Delta.overwrite(fixture[LabelVersion](s"C4/$day/label_version.jsonl"), Tables.clean("label_version"))
    Delta.overwrite(fixture[RecallClean](s"C4/$day/recall.jsonl"), Tables.clean("recall"))
  }

  private def run(runId: String): StageResult =
    new ChangeEventStage().run(RunContext(spark, runId, medsignal.common.Cadence.Daily, None))

  private def events: Seq[ChangeEvent] =
    Delta.readOrEmpty[ChangeEvent](ChangeEventStage.path).collect().toSeq.sortBy(e => (e.kind, e.objectKey))

  private def clear(path: String): Unit = {
    val dir = new java.io.File(path)
    if (dir.exists()) {
      def delete(f: java.io.File): Unit = {
        Option(f.listFiles()).toSeq.flatten.foreach(delete)
        f.delete()
      }
      delete(dir)
    }
  }

  override protected def beforeEach(): Unit = {
    super.beforeEach()
    (Seq(
      ChangeEventStage.path,
      Tables.results("Signal"),
      Tables.clean("label_version"),
      Tables.clean("recall")
    ) ++
      Seq(ChangeEventStage.SignalTable, ChangeEventStage.LabelTable, ChangeEventStage.RecallTable)
        .map(SnapshotState.path)).foreach(clear)
  }

  behavior of "ChangeEventStage"

  it should "produce no events on the first run" in {
    load("day1")
    val result = run("20261206-060000-aaaaaa")
    result.rowsOut shouldBe 0L
    result.rowsIn shouldBe 7L
    events shouldBe empty
  }

  it should "yield exactly the known new recall and label update for a replayed day" in {
    load("day1")
    run("20261206-060000-aaaaaa")
    load("day2")
    run("20261207-060000-bbbbbb").rowsOut shouldBe 2L
    val day2 = java.sql.Date.valueOf("2026-12-07")
    events shouldBe Seq(
      ChangeEvent(day2, ChangeEvent.LabelUpdated, "set-b", Some("1373463"), Some("7"), Some("8")),
      ChangeEvent(day2, ChangeEvent.RecallOpened, "D-0100-2024", Some("6809"), None, Some("Ongoing"))
    )
  }

  it should "add nothing when the same day is run again" in {
    load("day1")
    run("20261206-060000-aaaaaa")
    load("day2")
    run("20261207-060000-bbbbbb")
    // the snapshot now holds day 2, so a second run compares day 2 with itself
    run("20261207-070000-cccccc").rowsOut shouldBe 0L
    events should have length 2
  }

  it should "not append an event twice for the same run date" in {
    load("day1")
    run("20261206-060000-aaaaaa")
    load("day2")
    val events = ChangeRules.all(
      (Seq.empty[SignalState].toDS(), ChangeEventStage.signalsNow),
      (ChangeEventStage.labelsNow, ChangeEventStage.labelsNow),
      (ChangeEventStage.recallsNow, ChangeEventStage.recallsNow),
      ChangeEventStage.closedStatuses,
      java.sql.Date.valueOf("2026-12-07")
    )
    Delta.append(events, ChangeEventStage.path)
    ChangeEventStage.unseen(events).count() shouldBe 0L
  }

  it should "yield no events when signals.signal rebuilds the same rows" in {
    load("day1")
    run("20261206-060000-aaaaaa")
    Delta.overwrite(fixture[Signal]("C4/day1/signal.jsonl"), Tables.results("Signal"))
    run("20261207-060000-bbbbbb").rowsOut shouldBe 0L
    events shouldBe empty
  }

  it should "read the clean tables when results.Label and results.Recall do not exist" in {
    ChangeEventStage.labelSource shouldBe Tables.clean("label_version")
    ChangeEventStage.recallSource shouldBe Tables.clean("recall")
  }
}
