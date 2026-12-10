package medsignal.triage

import medsignal.common.Delta
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TriageSurvivesRebuildSpec extends AnyFlatSpec with Matchers with TriageFixture {

  behavior of "triage"

  it should "keep a dismissed signal dismissed after a full rebuild" in {
    dropTables()
    val db = databaseWithEvents("a4_rebuild")
    val merge = new TriageMergeStage(() => db)
    val status = new TriageStatusStage()

    // a first run applies the decisions
    writeSignals(fixtureSignals)
    merge.run(testContext())
    status.run(testContext())
    statuses(("1", "X")) shouldBe "dismiss"

    // a full rebuild: signals.signal writes every signal open again, and the decisions table is lost too
    writeSignals(fixtureSignals)
    dropTable(TriageMergeStage.Path)
    statuses.values.toSet shouldBe Set("open")
    Delta.exists(TriageMergeStage.Path) shouldBe false

    merge.run(testContext())
    status.run(testContext())

    statuses shouldBe Map(("1", "X") -> "dismiss", ("2", "Y") -> "escalate", ("3", "Z") -> "open")
    storedDecisions.map(_.eventId) shouldBe Seq("e1", "e2", "e3")
  }
}
