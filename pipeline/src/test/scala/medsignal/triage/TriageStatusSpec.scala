package medsignal.triage

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TriageStatusSpec extends AnyFlatSpec with Matchers with TriageFixture {

  import spark.implicits._

  behavior of "TriageStatus.latest"

  it should "keep the newest decision per signal" in {
    val decisions = Seq(
      decision("e1", "1", "X", "review", "2026-12-08 09:00:00"),
      decision("e2", "1", "X", "dismiss", "2026-12-08 10:00:00"),
      decision("e3", "2", "Y", "escalate", "2026-12-08 09:30:00")
    )

    val latest = TriageStatus.latest(decisions.toDS()).collect().toSeq.sortBy(_.rxcui)

    latest.map(d => (d.rxcui, d.term, d.decision, d.eventId)) shouldBe Seq(
      ("1", "X", "dismiss", "e2"),
      ("2", "Y", "escalate", "e3")
    )
  }

  it should "break ties by eventId" in {
    val sameMoment = Seq(
      decision("e7", "1", "X", "review", "2026-12-08 09:00:00"),
      decision("e9", "1", "X", "escalate", "2026-12-08 09:00:00"),
      decision("e8", "1", "X", "dismiss", "2026-12-08 09:00:00")
    )

    TriageStatus.latest(sameMoment.toDS()).collect().toSeq.map(_.eventId) shouldBe Seq("e9")
  }

  behavior of "TriageStatus.validate"

  it should "reject an unknown decision" in {
    val outcome = TriageStatus.validate(decision("e4", "2", "Y", "maybe", "2026-12-08 11:00:00"))

    outcome.left.map(_.takeWhile(_ != '(').trim) shouldBe Left("unknown decision 'maybe'")
  }

  it should "upper-case the term" in {
    val outcome =
      TriageStatus.validate(decision(" e1 ", " 1 ", " lactic acidosis ", "Dismiss", "2026-12-08 09:00:00"))

    outcome.map(d => (d.eventId, d.rxcui, d.term, d.decision)) shouldBe
      Right(("e1", "1", "LACTIC ACIDOSIS", "dismiss"))
  }

  it should "accept each of the three decisions" in {
    TriageStatus.Decisions shouldBe Set("review", "escalate", "dismiss")
    TriageStatus.Decisions.foreach { what =>
      TriageStatus.validate(decision("e1", "1", "X", what, "2026-12-08 09:00:00")).map(_.decision) shouldBe
        Right(what)
    }
  }

  it should "give every reason for an event with a blank signal" in {
    val outcome = TriageStatus.validate(decision("e5", " ", "", "review", "2026-12-08 09:00:00"))

    outcome shouldBe Left("blank rxcui; blank term")
  }

  it should "drop a blank note and keep a written one" in {
    val event = decision("e1", "1", "X", "review", "2026-12-08 09:00:00")

    TriageStatus.validate(event.copy(note = Some("  "))).map(_.note) shouldBe Right(None)
    TriageStatus.validate(event.copy(note = Some(" seen "))).map(_.note) shouldBe Right(Some("seen"))
  }

  behavior of "TriageStatus.changed"

  it should "return only the signals whose status differs" in {
    val signals = fixtureSignals.map(s => if (s.rxcui == "2") s.copy(triageStatus = "escalate") else s)
    val decided = Seq(
      decision("e2", "1", "X", "dismiss", "2026-12-08 10:00:00"),
      decision("e3", "2", "Y", "escalate", "2026-12-08 09:30:00")
    )

    val changed = TriageStatus.changed(signals.toDS(), decided.toDS()).collect().toSeq

    changed.map(s => (s.rxcui, s.term, s.triageStatus)) shouldBe Seq(("1", "X", "dismiss"))
  }
}
