package medsignal.api.home

import java.time.LocalDate

import medsignal.api.impact.Answer
import medsignal.api.purchases.{Concern, SiteRecall}
import medsignal.api.recall.CaseEvent
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

object HomeRulesSpec:

  def recall(number: String, classification: String, answer: Answer, day: Int = 1): SiteRecall =
    SiteRecall(
      number,
      classification,
      "Ongoing",
      Some("firm"),
      None,
      Some("product"),
      LocalDate.of(2026, 12, day),
      None,
      answer,
      "why",
      None,
      Nil
    )

class HomeRulesSpec extends AnyFlatSpec with Matchers:

  import HomeRulesSpec.recall

  private def figures(open: List[SiteRecall], cases: Map[String, List[CaseEvent]] = Map.empty) =
    HomeRules.recalls(open.map(Concern(_, false)), cases)

  private def event(step: String, assessed: Option[String] = None) =
    CaseEvent(step, assessed, None, "ab", "2026-12-30T00:00")

  behavior of "the home page rules"

  it should "list affected recalls without a closed case, Class I and newest first" in {
    val open = List(
      recall("D-2", "Class II", Answer.Affected),
      recall("D-1", "Class I", Answer.Affected, 2),
      recall("D-3", "Class I", Answer.Affected, 9),
      recall("D-4", "Class I", Answer.Affected),
      recall("D-5", "Class I", Answer.Affected),
      recall("D-6", "Class I", Answer.NoMatch)
    )
    val cases = Map(
      "D-4" -> List(event("assess", Some("affects_us")), event("close")),
      "D-5" -> List(event("assess", Some("not_us"))),
      "D-1" -> List(event("assess", Some("affects_us")))
    )
    val read = figures(open, cases)
    read.urgent.map(u => (u.recallNumber, u.hasCase)) shouldBe
      List(("D-3", false), ("D-1", true), ("D-2", false))
    (read.affected, read.urgentTotal) shouldBe (3, 3)
    read.byClass shouldBe List(ClassFigures("Class I", 2, 0), ClassFigures("Class II", 1, 0))
  }

  it should "count the cannot tell recalls nobody has assessed, and list at most five affected" in {
    val affected = (1 to 7).toList.map(i => recall(s"A-$i", "Class II", Answer.Affected))
    val unsure =
      List(recall("C-1", "Class I", Answer.CannotTell), recall("C-2", "Class III", Answer.CannotTell))
    val read = figures(affected ++ unsure, Map("C-2" -> List(event("assess", Some("cannot_tell")))))
    (read.urgent.size, read.urgentTotal) shouldBe (5, 7)
    (read.cannotTell, read.toCheck, read.toCheckClassOne) shouldBe (2, 1, 1)
  }

  it should "keep the recalls no purchase shows apart from the ones to assess" in {
    val bought = Concern(recall("C-1", "Class I", Answer.CannotTell), false)
    val unbought = List("U-1" -> "Class I", "U-2" -> "Class II")
      .map((number, cls) => Concern(recall(number, cls, Answer.CannotTell), true))
    val read = HomeRules.recalls(bought :: unbought, Map.empty)
    (read.toCheck, read.toCheckClassOne, read.cannotTell, read.notBought) shouldBe (1, 1, 1, 2)
    read.byClass shouldBe List(ClassFigures("Class I", 0, 1))
    // with no purchases loaded nothing is marked as not bought, so all of them are counted
    val all = figures((bought :: unbought).map(_.recall))
    (all.toCheck, all.toCheckClassOne, all.notBought) shouldBe (3, 2, 0)
  }

  it should "count each formulary drug in shortage once, by NDC product or whole name" in {
    val listed = List(
      ("Cisplatin Injection", None),
      ("Cisplatin Injection", None),
      ("Heparin Sodium", Some("000090001")),
      ("Carboplatin", None)
    )
    HomeRules.shortages(listed, List((Some("cisplatin"), None), (None, Some("00009000101")))) shouldBe 2
    HomeRules.shortages(listed, List((Some("platin"), None))) shouldBe 0
  }
