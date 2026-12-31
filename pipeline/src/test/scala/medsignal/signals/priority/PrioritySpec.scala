package medsignal.signals.priority

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PrioritySpec extends AnyFlatSpec with should.Matchers {

  private val settings = PrioritySettings(seriousShare = 0.5, rising = 0.5, perRelease = 3)

  private def c(term: String, serious: Double, growth: Double, first: String, score: Double): Candidate =
    Candidate("1", term, serious, growth, Some(first), score)

  private val candidates = Seq(
    c("IMPORTANT MOVING", 0.0, 1.0, "2020Q1", 0.1),
    c("IMPORTANT STILL", 0.0, 0.0, "2020Q1", 0.1),
    c("NEW", 0.9, 0.0, "2026Q3", 3.0),
    c("RISING", 0.9, 0.5, "2020Q1", 2.0),
    c("RISING LOW", 0.9, 2.0, "2020Q1", 1.0),
    c("STILL", 0.9, 0.0, "2020Q1", 9.0),
    c("NOT SERIOUS", 0.1, 2.0, "2020Q1", 9.0)
  )

  private val ranked =
    Priority
      .rank(candidates, Set("IMPORTANT MOVING", "IMPORTANT STILL"), Some("2026Q3"), settings)
      .map(p => p.term -> ((p.tier, p.queued)))
      .toMap

  behavior of "Priority.rank"

  it should "queue every important event and fill the release with serious new or rising signals" in {
    ranked shouldBe Map(
      "IMPORTANT MOVING" -> ((1, true)),
      "IMPORTANT STILL" -> ((1, true)),
      "NEW" -> ((2, true)),
      "RISING" -> ((2, true)),
      "RISING LOW" -> ((2, false)),
      "STILL" -> ((3, false)),
      "NOT SERIOUS" -> ((3, false))
    )
  }
}
