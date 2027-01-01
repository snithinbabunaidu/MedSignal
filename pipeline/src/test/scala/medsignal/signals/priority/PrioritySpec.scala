package medsignal.signals.priority

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PrioritySpec extends AnyFlatSpec with should.Matchers {

  private val settings = PrioritySettings(seriousShare = 0.5, rising = 0.5, perRelease = 3)

  private def c(term: String, serious: Double, growth: Double, first: String, score: Double): Candidate =
    Candidate("1", term, serious, growth, Some(first), score, 20L)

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

  private def moving(rxcui: String, term: String, score: Double): Candidate =
    Candidate(rxcui, term, 0.9, 1.0, Some("2020Q1"), score, 20L)

  private def queuedOf(candidates: Seq[Candidate], decided: Map[(String, String), Decided]) =
    Priority
      .rank(candidates, Set.empty, Some("2026Q3"), settings, decided)
      .filter(_.queued)
      .map(p => (p.rxcui, p.term))
      .toSet

  it should "give every drug a place before a drug gets a second one" in {
    val candidates = Seq(moving("1", "A", 9.0), moving("1", "B", 8.0), moving("1", "C", 7.0)) ++
      Seq(moving("2", "D", 1.0), moving("3", "E", 0.5))

    queuedOf(candidates, Map.empty) shouldBe Set("1" -> "A", "2" -> "D", "3" -> "E")
  }

  it should "give no place to a decided signal until a dismissed one reopens" in {
    val candidates = Seq("A", "B", "C", "D", "E", "F").zipWithIndex.map { case (t, i) =>
      moving("1", t, 9.0 - i)
    }
    val decided = Map(
      ("1", "A") -> Decided("review", Some(20L)),
      ("1", "B") -> Decided("dismiss", Some(20L)),
      ("1", "C") -> Decided("dismiss", Some(10L))
    )

    // A stays listed without a place, B is gone, C has doubled and takes one of the three places
    queuedOf(candidates, decided) shouldBe Set("1" -> "A", "1" -> "C", "1" -> "D", "1" -> "E")
  }

  it should "not reopen a dismissal whose cases are unknown" in {
    queuedOf(Seq(moving("1", "A", 9.0)), Map(("1", "A") -> Decided("dismiss", None))) shouldBe empty
  }

  it should "reopen at one and a half times the cases and at least 5 more" in {
    Priority.reopened(15L, 10L) shouldBe true
    Priority.reopened(14L, 10L) shouldBe false
    Priority.reopened(7L, 4L) shouldBe false
  }
}
