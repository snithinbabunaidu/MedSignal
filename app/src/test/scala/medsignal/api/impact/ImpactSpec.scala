package medsignal.api.impact

import java.time.LocalDate

import medsignal.api.site.{Notice, NoticeCode}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ImpactSpec extends AnyFlatSpec with should.Matchers:

  private val Ndc = "00409123401"

  private def notice(
      code: String,
      product: String = "Vancomycin Injection, 1 g vial",
      allLots: Boolean = false,
      range: Boolean = false
  ) =
    Notice(
      "D-1",
      Some("11124"),
      "Class I",
      "Ongoing",
      None,
      Some(product),
      Some(code),
      None,
      LocalDate.of(2026, 12, 1),
      None,
      1,
      1,
      allLots,
      range
    )

  private val ndc = NoticeCode("D-1", "ndc11", Ndc, "product_description", "0409-1234-01", 0)
  private def lot(code: String) = NoticeCode("D-1", "lot", code, "code_info", code, 0)

  private def answer(item: Item, n: Notice, codes: NoticeCode*) =
    Impact.assess(item, n, codes).map(f => (f.answer, f.why))

  private def item(lot: String = null, ndc: String = Ndc, name: String = null) =
    Item(Option(ndc), Option(lot), Option(name))

  import Answer.*

  behavior of "one product against one recall"

  it should "be affected by a listed lot, however it is written" in {
    val n = notice("Lot AB-1234, exp 05/27")
    answer(item("AB-1234"), n, ndc, lot("AB-1234")) shouldBe Some((Affected, Impact.LotListed))
    answer(item("ab1234"), n, ndc, lot("AB-1234")) shouldBe Some((Affected, Impact.LotListed))
  }

  it should "be affected by a lot that only the text holds" in {
    answer(item("ZX9911"), notice("Lots: ZX9910, ZX9911"), ndc, lot("ZX9910")) shouldBe
      Some((Affected, Impact.LotListed))
  }

  it should "be affected by any lot when all lots are recalled, with no lot given too" in {
    answer(item("Q1"), notice("All lots", allLots = true), ndc) shouldBe Some((Affected, Impact.AllLots))
    answer(item(), notice("All lots", allLots = true), ndc) shouldBe Some((Affected, Impact.AllLots))
  }

  it should "not match a lot that the recall does not name" in {
    answer(item("CD5678"), notice("Lot AB1234"), ndc, lot("AB1234")) shouldBe
      Some((NoMatch, Impact.LotNotListed))
  }

  it should "meet another package of the same product" in {
    answer(item("AB1234", "00409123402"), notice("Lot AB1234"), ndc, lot("AB1234")).map(_._1) shouldBe
      Some(Affected)
  }

  behavior of "what cannot be told"

  it should "say so for a range, no lot given and no lots read" in {
    answer(item("150"), notice("Lots 100 to 200", range = true), ndc, lot("100")) shouldBe
      Some((CannotTell, Impact.LotRange))
    answer(item(), notice("Lot AB1234"), ndc, lot("AB1234")) shouldBe Some((CannotTell, Impact.NoLotGiven))
    answer(item("AB1234"), notice("see letter"), ndc) shouldBe Some((CannotTell, Impact.NoLotsRead))
  }

  it should "never rule out a short lot, which the reader can miss" in {
    answer(item("42"), notice("Lot#: 39,40,41,42,43"), ndc, lot("39")) shouldBe
      Some((CannotTell, Impact.LotUnsure))
  }

  it should "never rule out a lot the text writes in another way" in {
    answer(item("AB1234"), notice("Lot XY99; AB 12-34"), ndc, lot("XY99")) shouldBe
      Some((CannotTell, Impact.LotUnsure))
  }

  it should "say so when only the name meets and the recall gives no NDC" in {
    answer(item("K1", name = "vancomycin"), notice("Lot AB1234"), lot("AB1234")) shouldBe
      Some((CannotTell, Impact.NameOnly))
  }

  it should "say so when name and lot meet under another NDC" in {
    answer(item("AB1234", "11111222233", "vancomycin"), notice("Lot AB1234"), ndc, lot("AB1234")) shouldBe
      Some((CannotTell, Impact.NameLotOtherNdc))
  }

  behavior of "names and unrelated recalls"

  it should "be affected when name and lot meet and the recall gives no NDC" in {
    answer(item("AB1234", name = "vancomycin"), notice("Lot AB1234"), lot("AB1234")) shouldBe
      Some((Affected, Impact.NameAndLot))
  }

  it should "find nothing for another drug, or the same drug of another maker" in {
    answer(item("AB1234", "11111222233", "heparin"), notice("Lot AB1234"), ndc, lot("AB1234")) shouldBe None
    answer(
      item("CD5678", "11111222233", "vancomycin"),
      notice("Lot AB1234"),
      ndc,
      lot("AB1234")
    ) shouldBe None
  }

  it should "give the most serious answer over several recalls" in {
    Answer.worst(List(NoMatch, CannotTell)) shouldBe CannotTell
    Answer.worst(Nil) shouldBe NoMatch
  }

  behavior of "a lot cell that holds more than the lot"

  // D-0001-2026, NDC 68382-0920-06
  private val Real = "E409308"
  private def cell(written: String, listed: String = Real) =
    answer(item(written), notice(s"Lot $listed, exp 05/2027"), ndc, lot(listed)).map(_._1)

  it should "never answer no match for a listed lot with noise around it" in {
    for written <- List("E409308 EXP 05/2027", "E409308; ZZ9999", "ZZ9999, E409308", "LOT# E409308") do
      withClue(written)(cell(written) shouldBe Some(Affected))
    cell("LOT# 19242028", "19242028") shouldBe Some(Affected)
    cell("Lot: 19242028", "19242028") shouldBe Some(Affected)
    for written <- List("E409308-01", "E409308.0", "LOTE409308", "E4O93O8", "E409308/2") do
      withClue(written)(cell(written) shouldBe Some(CannotTell))
    answer(item("E409308-01"), notice("Lot E409308"), ndc, lot(Real)).map(_._2) shouldBe
      Some(Impact.lotLike(Real))
  }

  it should "say no match only for one clean lot that resembles no listed one" in {
    cell("ZZ9999") shouldBe Some(NoMatch)
    cell("07212026@18") shouldBe Some(NoMatch)
    for written <- List("ZZ9999 EXP 05/2027", "ZZ9999; QQ1111", "N/A", "UNKNOWN") do
      withClue(written)(cell(written) shouldBe Some(CannotTell))
  }

  it should "not take a short listed lot to be part of every longer one" in {
    cell("A1J0177", "J01") shouldBe Some(NoMatch)
    cell("J01 EXP 05/2027", "J01") shouldBe Some(CannotTell)
  }

  behavior of "a line with no description"

  // D-0004-2026 gives no NDC
  it should "not be silent about a lot that a recall without an NDC names" in {
    val n = notice("Lot C2427010")
    for written <- List("C2427010", "C2427010 EXP 05/2027") do
      answer(item(written), n, lot("C2427010")) shouldBe Some((CannotTell, Impact.NoNameLot))
    answer(item("C2427011"), n, lot("C2427010")) shouldBe None
    answer(item("1234"), notice("Lot 1234"), lot("1234")) shouldBe None
    // a recall whose NDC can be compared is not about this product
    answer(item("C2427010", "11111222233"), n, ndc, lot("C2427010")) shouldBe None
  }
