package medsignal.triage

import medsignal.common.StageResult
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TriageStatusStageSpec extends AnyFlatSpec with Matchers with TriageFixture with BeforeAndAfterEach {

  override protected def beforeEach(): Unit = {
    super.beforeEach()
    dropTables()
    writeSignals(fixtureSignals)
  }

  /** The valid events of the fixture, as `triage.merge` stores them. */
  private val decisions: Seq[TriageDecision] = Seq(
    decision("e1", "1", "X", "review", "2026-12-08 09:00:00"),
    decision("e2", "1", "X", "dismiss", "2026-12-08 10:00:00"),
    decision("e3", "2", "Y", "escalate", "2026-12-08 09:30:00")
  )

  private def run(): StageResult = new TriageStatusStage().run(testContext())

  behavior of "TriageStatusStage"

  it should "set triageStatus from the latest decision" in {
    writeDecisions(decisions)

    run() shouldBe StageResult(rowsIn = 3L, rowsOut = 2L, rowsRejected = 0L)

    statuses shouldBe Map(("1", "X") -> "dismiss", ("2", "Y") -> "escalate", ("3", "Z") -> "open")
  }

  it should "change no other column" in {
    writeDecisions(decisions)

    run()

    storedSignals.map(_.copy(triageStatus = "open")) shouldBe fixtureSignals
  }

  it should "write nothing when nothing changed" in {
    writeDecisions(decisions)
    run()
    val version = tableVersion(TriageStatusStage.SignalPath)

    run() shouldBe StageResult(rowsIn = 3L, rowsOut = 0L, rowsRejected = 0L)

    tableVersion(TriageStatusStage.SignalPath) shouldBe version
  }

  it should "write nothing when no decision was ever made" in {
    val version = tableVersion(TriageStatusStage.SignalPath)

    run() shouldBe StageResult(rowsIn = 3L, rowsOut = 0L, rowsRejected = 0L)

    tableVersion(TriageStatusStage.SignalPath) shouldBe version
    statuses.values.toSet shouldBe Set("open")
  }

  it should "ignore a decision for a signal that is absent" in {
    writeDecisions(decisions :+ decision("e6", "9", "NOT A SIGNAL", "dismiss", "2026-12-08 12:00:00"))

    run() shouldBe StageResult(rowsIn = 3L, rowsOut = 2L, rowsRejected = 0L)

    storedSignals.map(s => (s.rxcui, s.term)) shouldBe Seq(("1", "X"), ("2", "Y"), ("3", "Z"))
    statuses(("3", "Z")) shouldBe "open"
  }

  it should "apply a later decision over an earlier one" in {
    writeDecisions(decisions)
    run()
    writeDecisions(decisions :+ decision("e7", "1", "X", "escalate", "2026-12-09 08:00:00"))

    run() shouldBe StageResult(rowsIn = 3L, rowsOut = 1L, rowsRejected = 0L)

    statuses(("1", "X")) shouldBe "escalate"
  }

  it should "do nothing when results.Signal does not exist" in {
    dropTables()
    writeDecisions(decisions)

    run() shouldBe StageResult(0L, 0L, 0L)
  }
}
