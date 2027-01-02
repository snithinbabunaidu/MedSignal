package medsignal.api.signalfile

import java.time.{LocalDate, LocalDateTime}

import medsignal.api.home.{HomeRules, NoticeFigures, RecallNews}
import medsignal.api.signals.OurDrugs
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class SignalAgeSpec extends AnyFlatSpec with should.Matchers:

  "signals" should "be outdated once FDA should have published the next quarter" in {
    HomeRules.outdated(Some("2026Q3"), LocalDate.of(2027, 1, 1)) shouldBe false
    HomeRules.outdated(Some("2026Q3"), LocalDate.of(2027, 4, 18)) shouldBe false
    HomeRules.outdated(Some("2026Q3"), LocalDate.of(2027, 4, 19)) shouldBe true
    HomeRules.outdated(Some("2025Q4"), LocalDate.of(2027, 1, 1)) shouldBe true
    List(None, Some(""), Some("2026Q9"), Some("soon")).foreach(
      HomeRules.outdated(_, LocalDate.of(2027, 1, 1)) shouldBe false
    )
  }

  "the change answer" should "say that a signals file was loaded" in {
    val since = LocalDateTime.of(2027, 1, 1, 7, 0)
    val load = LastLoad(since.plusHours(1), since.minusDays(3))
    val data = HomeRules.withFile(HomeRules.NoChangeRecord, Some(load))
    data.line should (include("made on 2026-12-29") and include("loaded on 2027-01-01"))
    def answer(newFile: Boolean) = HomeRules.changesAnswer(
      since,
      Some(data),
      Some(RecallNews(0, Nil, Some(since.plusHours(2).toString))),
      Some(NoticeFigures(0, Nil)),
      false,
      newFile
    )
    answer(true) shouldBe "Since 2027-01-01: 1 signals file loaded."
    answer(false) shouldBe "Nothing changed since 2027-01-01."
  }

  "a drug list" should "be matched by drug id or by the drug's name as whole words" in {
    val drugs =
      List("1" -> "aspirin", "2" -> "insulin glargine", "3" -> "lisinopril", "4" -> "hydrochlorothiazide")
    def match1(name: String, rxcui: Option[String] = None) =
      OurDrugs.matched(List((Some(name), rxcui)), drugs).drugs.toSet
    match1("ASPIRIN 81MG EC TAB") shouldBe Set("1")
    match1("Aspirinum") shouldBe empty
    match1("Insulin Glargine-yfgn 100 units/mL") shouldBe Set("2")
    match1("insulin") shouldBe empty
    match1("Lisinopril/Hydrochlorothiazide") shouldBe Set("3", "4")
    match1("Ecotrin", Some("1")) shouldBe Set("1")
    val all = OurDrugs.matched(
      List((Some("Zzz"), None), (Some("zzz "), None), (None, None), (Some("aspirin"), None)),
      drugs
    )
    (all.names, all.ndcOnly) shouldBe (List("aspirin"), 1)
  }
