package medsignal.changes

import java.sql.Date

import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ChangeRulesSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val day = Date.valueOf("2026-12-07")
  private val closed = Set("terminated", "completed")

  private def signal(term: String, status: String = "unlabeled", score: Double = 1.23456) =
    SignalState("6809", term, score, status)

  private def recall(number: String, status: String) = RecallState(number, Some("6809"), status)

  behavior of "ChangeRules.newSignals"

  it should "fire for a signal absent before, with the score to three decimals" in {
    val events =
      ChangeRules.newSignals(Seq(signal("RASH")).toDS(), Seq(signal("RASH"), signal("HEADACHE")).toDS(), day)
    events.collect().toSeq shouldBe Seq(
      ChangeEvent(day, ChangeEvent.NewSignal, "6809|HEADACHE", Some("6809"), None, Some("1.235"))
    )
  }

  it should "not fire for a signal present on both days" in {
    ChangeRules
      .newSignals(Seq(signal("RASH")).toDS(), Seq(signal("RASH", score = 9.0)).toDS(), day)
      .count() shouldBe 0
  }

  it should "not fire for a signal that disappears" in {
    ChangeRules.newSignals(Seq(signal("RASH")).toDS(), Seq.empty[SignalState].toDS(), day).count() shouldBe 0
  }

  behavior of "ChangeRules.signalsLabeled"

  it should "fire when unlabeled becomes labeled" in {
    val events =
      ChangeRules.signalsLabeled(
        Seq(signal("RASH", "unlabeled")).toDS(),
        Seq(signal("RASH", "labeled")).toDS(),
        day
      )
    events.collect().toSeq shouldBe Seq(
      ChangeEvent(
        day,
        ChangeEvent.SignalLabeled,
        "6809|RASH",
        Some("6809"),
        Some("unlabeled"),
        Some("labeled")
      )
    )
  }

  it should "not fire when no_label becomes labeled" in {
    ChangeRules
      .signalsLabeled(Seq(signal("RASH", "no_label")).toDS(), Seq(signal("RASH", "labeled")).toDS(), day)
      .count() shouldBe 0
  }

  behavior of "ChangeRules.labelsUpdated"

  it should "fire when a reference setId gains a version" in {
    val before = Seq(LabelState("set-a", 3, "6809", isReference = true)).toDS()
    val after = Seq(
      LabelState("set-a", 3, "6809", isReference = false),
      LabelState("set-a", 4, "6809", isReference = true)
    ).toDS()
    ChangeRules.labelsUpdated(before, after, day).collect().toSeq shouldBe Seq(
      ChangeEvent(day, ChangeEvent.LabelUpdated, "set-a", Some("6809"), Some("3"), Some("4"))
    )
  }

  it should "not fire for a new version of a label that is not a reference label" in {
    val before = Seq(LabelState("set-c", 2, "6809", isReference = false)).toDS()
    val after = Seq(LabelState("set-c", 2, "6809", false), LabelState("set-c", 3, "6809", false)).toDS()
    ChangeRules.labelsUpdated(before, after, day).count() shouldBe 0
  }

  it should "not fire for a setId seen for the first time" in {
    val after = Seq(LabelState("set-new", 1, "6809", isReference = true)).toDS()
    ChangeRules.labelsUpdated(Seq.empty[LabelState].toDS(), after, day).count() shouldBe 0
  }

  behavior of "ChangeRules.recallsOpened"

  it should "fire for a new ongoing recall" in {
    val events = ChangeRules.recallsOpened(
      Seq.empty[RecallState].toDS(),
      Seq(recall("R1", "Ongoing")).toDS(),
      closed,
      day
    )
    events.collect().toSeq shouldBe Seq(
      ChangeEvent(day, ChangeEvent.RecallOpened, "R1", Some("6809"), None, Some("Ongoing"))
    )
  }

  it should "not fire for a new recall that is already terminated" in {
    ChangeRules
      .recallsOpened(Seq.empty[RecallState].toDS(), Seq(recall("R1", "Terminated")).toDS(), closed, day)
      .count() shouldBe 0
  }

  behavior of "ChangeRules.recallsClosed"

  it should "fire when an open recall becomes terminated, whatever the case of the status" in {
    val events = ChangeRules.recallsClosed(
      Seq(recall("R1", "Ongoing")).toDS(),
      Seq(recall("R1", "TERMINATED")).toDS(),
      closed,
      day
    )
    events.collect().toSeq shouldBe Seq(
      ChangeEvent(day, ChangeEvent.RecallClosed, "R1", Some("6809"), Some("Ongoing"), Some("TERMINATED"))
    )
  }

  it should "not fire for a recall terminated on both days" in {
    ChangeRules
      .recallsClosed(
        Seq(recall("R1", "Terminated")).toDS(),
        Seq(recall("R1", "Terminated")).toDS(),
        closed,
        day
      )
      .count() shouldBe 0
  }

  behavior of "ChangeEventStage.runDate"

  it should "read the UTC date at the start of a run id" in {
    ChangeEventStage.runDate("20261207-093000-a1b2c3") shouldBe Date.valueOf("2026-12-07")
  }
}
