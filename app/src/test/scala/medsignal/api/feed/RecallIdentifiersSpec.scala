package medsignal.api.feed

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The pipeline's `RecallIdentifiersSpec`. The texts are cut from openFDA recalls, shortened. */
class RecallIdentifiersSpec extends AnyFlatSpec with Matchers {

  import RecallIdentifiers._

  private def ndc(text: String): Seq[(String, String)] = ndcs(text, CodeField).map(i => (i.kind, i.value))

  private def lot(text: String): Seq[String] = lots(text, CodeField).map(_.value)

  behavior of "ndcs"

  it should "pad each of the three 10-digit forms and the 11-digit form to 5-4-2" in {
    ndc("NDC 0591-2170-19") shouldBe Seq(Ndc11 -> "00591217019")
    ndc("NDC: 12345-678-90") shouldBe Seq(Ndc11 -> "12345067890")
    ndc("NDC 12345-6789-0") shouldBe Seq(Ndc11 -> "12345678900")
    ndc("(12345-6789-01)") shouldBe Seq(Ndc11 -> "12345678901")
    ndc("NDC# 12345678901") shouldBe Seq(Ndc11 -> "12345678901")
  }

  it should "allow a space beside a dash" in {
    ndc("NDC 68001- 333-00") shouldBe Seq(Ndc11 -> "68001033300")
  }

  it should "take a code without a package segment only after the word NDC" in {
    ndc("NDC 12345-678") shouldBe Seq(Ndc9 -> "123450678")
    ndc("Lot 36-260043, store 43017-1094") shouldBe empty
  }

  it should "read a code stuck to the word NDC, spaced, or without dashes" in {
    ndc("NDC-69676-0077-9") shouldBe Seq(Ndc11 -> "69676007709")
    ndc("NDC 50428 4221 68") shouldBe Seq(Ndc11 -> "50428422168")
    ndc("NDC 3321678092 All lots") shouldBe Seq(Ndc10 -> "3321678092")
  }

  it should "not read a date, a lot, a phone number, a ZIP code or an unnamed code as an NDC" in {
    ndc("Alhambra, CA 91801-7081, 1(800) 600-0800, store 3321678092") shouldBe empty
    ndc("Exp 10/31/2025, 2024-01-15, call 800-555-1234, Lot 1220018755") shouldBe empty
  }

  it should "say where it was found" in {
    val found = ndcs("Bottle, NDC 0591-2170-19.", ProductField).head
    found.found shouldBe "0591-2170-19"
    "Bottle, NDC 0591-2170-19.".substring(found.start, found.start + found.found.length) shouldBe found.found
  }

  behavior of "lots"

  it should "read lots and leave dates out" in {
    lot("Lot #: T1110, Exp: 1/7/2027; T1111, Exp: 09/2025; 2D09A, EXP 30-Nov-20; 27DEC2025") shouldBe
      Seq("T1110", "T1111", "2D09A")
  }

  it should "read lots listed with no word before them" in {
    lot("KP50867, exp 10/31/2022, t10282014@28, 08-2021-18@1") shouldBe
      Seq("KP50867", "T10282014@28", "08-2021-18@1")
  }

  it should "split a lot word stuck to its lot" in {
    lot("Lots15952, Lot:AB12") shouldBe Seq("15952", "AB12")
  }

  it should "keep a short lot straight after the word lot, and a plus inside a lot" in {
    lot("Lot 54, Exp: 1/14/2016") shouldBe Seq("54")
    lot("Lot #: 10212019+53138, Exp 11/19/2020") shouldBe Seq("10212019+53138")
    lot("45075 Discard by:8/7/2020") shouldBe Seq("45075")
  }

  it should "leave out NDCs, strengths and counts" in {
    lot("NDC 0591-2170-19 Lot 1208002A, 500mg, 100ct, 10mg/mL") shouldBe Seq("1208002A")
  }

  behavior of "the lot flags"

  it should "see all lots and all product in date" in {
    Seq(
      "All Lots",
      "all lots within expiry",
      "All lot numbers within expiry.",
      "All product remaining within expiry",
      "All unexpired lots",
      "All sterile products compounded"
    ).foreach(t => withClue(t)(saysAllLots(t) shouldBe true))
    saysAllLots("Lot 1234, small quantity") shouldBe false
  }

  it should "see a range of lots" in {
    saysRange("RX numbers from 311976 to 314888") shouldBe true
    saysRange("Lots 4500A through 4520A") shouldBe true
    saysRange("Lots distributed 01/05/2012 to 02/12/2015") shouldBe false
  }

  behavior of "read"

  it should "give each identifier once, lots from the product text only after the word lot" in {
    val found = read("Drug 500 mg, NDC 0591-2170-19, Lot AB123", "NDC 0591-2170-19 Lot: CD456", "")
    found.map(i => (i.kind, i.value, i.field)) shouldBe Seq(
      (Ndc11, "00591217019", CodeField),
      (Lot, "CD456", CodeField),
      (Lot, "AB123", ProductField)
    )
  }

  behavior of "reasonWithoutNdc"

  it should "name why" in {
    reasonWithoutNdc("Tablets, NDCs", "All lots") shouldBe UnreadableNdc
    reasonWithoutNdc("Antacid, UPC 0 41250 00000", "") shouldBe OtherCodesOnly
    reasonWithoutNdc("Drug in syringe", "BUD 8/1/2017") shouldBe CompoundedNoNdc
    reasonWithoutNdc("Hand soap", "All lots") shouldBe NoCode
  }

  it should "not take a package size, a strength or a count for a lot" in {
    def read(text: String) = RecallIdentifiers.lots(text, "code_info").map(_.value)
    read("a) 30s; DT3023019A; c) 1000s; DT3022108A") shouldBe Seq("DT3023019A", "DT3022108A")
    read("b) 100 count bottle: RV2376; [30-count] 100's, 1440 bottles, 100 mg, 0.125 mg") shouldBe Seq(
      "RV2376"
    )
    read("Lots 073S, 614S, 15177013S") shouldBe Seq("073S", "614S", "15177013S")
  }
}
