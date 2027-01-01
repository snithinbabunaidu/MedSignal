package medsignal.api.home

import java.time.{LocalDate, LocalDateTime}

import medsignal.api.ChangeEvent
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

  it should "write a reaction as a sentence would, keeping names" in {
    HomeRules.reaction("ACUTE KIDNEY INJURY") shouldBe "Acute kidney injury"
    HomeRules.reaction("STEVENS-JOHNSON SYNDROME") shouldBe "Stevens-Johnson syndrome"
    HomeRules.reaction("ELECTROCARDIOGRAM QT PROLONGED") shouldBe "Electrocardiogram QT prolonged"
    HomeRules.reaction("VITAMIN B12 DEFICIENCY") shouldBe "Vitamin B12 deficiency"
    HomeRules.reaction("HEPATITIS B REACTIVATION") shouldBe "Hepatitis B reactivation"
  }

  it should "answer about recalls without ever saying that nothing is wrong" in {
    val day = Some(LocalDate.of(2026, 12, 28))
    val quiet = Some(figures(Nil))
    val both = Some(
      figures(List(recall("D-1", "Class I", Answer.Affected), recall("D-2", "Class I", Answer.CannotTell)))
    )
    val unsure = Some(figures(List(recall("D-2", "Class I", Answer.CannotTell))))
    def answer(r: Option[RecallFigures], matchable: Boolean = true, stale: Boolean = false) =
      HomeRules.recallsAnswer(r, matchable, day, stale)
    answer(None) shouldBe "Recalls could not be matched."
    answer(quiet, matchable = false) shouldBe "Nothing can be matched yet."
    HomeRules.recallsAnswer(quiet, true, None, true) shouldBe "No recall data is loaded."
    answer(quiet) shouldBe "No recall is waiting to be assessed or acted on. Data as of 2026-12-28."
    answer(both) shouldBe "1 recall affects you, and 1 more cannot be told."
    answer(unsure) shouldBe "No recall is known to affect you, but 1 recall cannot be told."
    answer(quiet, stale = true) should endWith("The recall list is out of date.")
    List(quiet, both, unsure, None).foreach(r => answer(r).toLowerCase should not include "safe")
  }

  it should "say how many reactions were not found on the label, and for which drugs it cannot be told" in {
    def answer(count: Long, without: Int) =
      HomeRules.signalsAnswer(Some(SignalFigures(true, count, Nil, true, without, None)))
    answer(1600, 0) shouldBe "1,600 reactions in the review queue were not found on the drug's label."
    answer(1, 1) shouldBe
      "1 reaction in the review queue was not found on the drug's label. 1 drug has no label to compare with."
    answer(0, 0) shouldBe "The review queue holds no reaction that is missing from its drug's label."
  }

  it should "say what the AI found of them, and never let an unread label pass for agreement" in {
    def line(found: Long, everyLabel: Boolean) = HomeRules.aiDoubts(Some((found, everyLabel))).line
    line(1, true) shouldBe
      "The AI did find 1 of those reactions on the label. Nobody has checked it yet."
    line(1234, false) shouldBe "The AI did find 1,234 of those reactions on the label. " +
      "Nobody has checked them yet. The AI has not read every label in full."
    line(
      0,
      false
    ) shouldBe "No reaction counted here that the AI found on the label is waiting for a check." +
      " The AI has not read every label in full."
    HomeRules.aiDoubts(None) shouldBe
      AiDoubts(false, 0, "The AI reading could not be read, so it is not known what the AI found.")
  }

  it should "compare the newest update with the one before it" in {
    val yesterday = LocalDate.of(2026, 12, 30)
    def day(d: Int) = LocalDate.of(2026, 12, d)
    val found = List(ChangeEvent(day(23), "label_updated", "set", Some("1"), Some("1"), Some("2")))
    // a later update that found nothing has only its day
    val later = HomeRules.dataChanges(found, List(day(30), day(23)), Map.empty, yesterday)
    (later.checked, later.since, later.items) shouldBe (Some("2026-12-30"), Some("2026-12-23"), Nil)
    val never = HomeRules.dataChanges(Nil, Nil, Map.empty, yesterday)
    (never.checked, never.line) shouldBe (None, "No change in signals or labels has been recorded yet.")
    val many = (1 to 7).toList.map(i => ChangeEvent(day(30), "new_signal", s"1|T$i", Some("1"), None, None))
    val read = HomeRules.dataChanges(many, Nil, Map("1" -> "drug"), yesterday)
    (read.counts, read.items.size) shouldBe (List(KindCount("new_signal", 7)), HomeRules.ChangesShown)
    read.items.head.drug shouldBe Some("drug")
  }

  it should "not say nothing changed while the recall list is out of date" in {
    val yesterday = LocalDateTime.of(2026, 12, 30, 7, 0)
    def answer(stale: Boolean) = HomeRules.changesAnswer(
      yesterday,
      Some(HomeRules.NoChangeRecord),
      Some(RecallNews(0, Nil, Some("2026-12-31T06:55"))),
      Some(NoticeFigures(0, Nil)),
      stale
    )
    answer(false) shouldBe "Nothing changed since 2026-12-30."
    answer(true) shouldBe "Not known: the recall list has not been updated in the last 24 hours."
  }
