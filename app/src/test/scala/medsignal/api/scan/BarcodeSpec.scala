package medsignal.api.scan

import java.time.LocalDate

import medsignal.api.site.Watch
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

object Gtin:

  /** `body` with its check digit. */
  def checked(body: String): String =
    val sum = body.reverse.zipWithIndex.map((c, i) => c.asDigit * (if i % 2 == 0 then 3 else 1)).sum
    body + (10 - sum % 10) % 10

  def upc(ten: String): String = checked("3" + ten)
  def fourteen(ten: String, indicator: Int = 0): String = checked(s"${indicator}03$ten")

class BarcodeSpec extends AnyFlatSpec with should.Matchers:

  private val Ten = "0409123401"
  private val Forms = List("00409123401", "04091023401", "04091234001")
  private val G = Gtin.fourteen(Ten)
  private val GS = Barcode.Separator.toString
  private val Expiry = Some(LocalDate.of(2027, 8, 31))

  private def read(code: String): Scan = Barcode.read(code).fold(u => fail(s"$code: ${u.error}"), identity)
  private def refused(code: String): Unreadable =
    Barcode.read(code).fold(identity, s => fail(s"$code was read as $s"))

  private def expect(code: String, serial: Option[String] = None) =
    val s = read(code)
    (s.ndcs, s.lots, s.lotCertain, s.expiry, s.serial) shouldBe
      (Forms, List("AB4711"), true, Expiry, serial)

  behavior of "a GS1 element string"

  it should "be read from DataMatrix, GS1-128 and QR, with or without the symbology prefix" in {
    val body = s"01${G}1727083110AB4711"
    List("]d2", "]C1", "]Q3", "").foreach(p => expect(p + body))
    expect("]d2" + GS + body)
    expect(GS + body + GS)
  }

  it should "split at the FNC1 character and at what keyboards turn it into" in {
    List(GS, "<GS>", "^]", "{GS}", "|", "~", "␝", "\t").foreach { sep =>
      expect(s"]d201${G}1727083110AB4711${sep}21SER123", serial = Some("SER123"))
      expect(s"01${G}21SER123${sep}1727083110AB4711", serial = Some("SER123"))
    }
  }

  it should "be read in the printed form with brackets" in {
    expect(s"(01)$G(17)270831(10)AB4711")
    expect(s"(01) $G (17) 270831 (10) AB4711 (21) S1", serial = Some("S1"))
  }

  it should "take day 00 as the end of the month" in {
    read(s"(01)$G(17)280200").expiry shouldBe Some(LocalDate.of(2028, 2, 29))
    read(s"(01)$G(17)270200").expiry shouldBe Some(LocalDate.of(2027, 2, 28))
  }

  it should "skip other identifiers by their length" in {
    expect(s"01${G}1127010117270831" + "30100" + GS + "10AB4711")
    expect(s"01${G}31020012341727083110AB4711")
    expect(s"01${G}240PART9${GS}1727083110AB4711")
  }

  it should "not decide where a lot ends when the separator was dropped" in {
    val s = read(s"01${G}1727083110AB4721XYZ")
    (s.lotCertain, s.lots) shouldBe (false, List("AB4721XYZ", "AB47"))

    val dateAfter = read(s"01${G}10AB471117270831")
    dateAfter.lotCertain shouldBe false
    dateAfter.lots should contain("AB4711")

    // the serial number came first and swallows the lot
    val serialFirst = read(s"01${G}21S11727083110AB4711")
    serialFirst.lotCertain shouldBe false
    serialFirst.lots should contain("AB4711")
    serialFirst.ndcs shouldBe Forms
  }

  it should "keep what it read of a damaged code and say so" in {
    val s = read(s"]d201${G}17270831${GS}??garbage")
    (s.ndcs, s.lotCertain, s.notes) shouldBe (Forms, false, List(Barcode.PartUnread))
  }

  it should "say when there is no product code, and still give the lot" in {
    val u = refused("]d21727083110AB4711")
    (u.lot, u.expiry) shouldBe (Some("AB4711"), Expiry)
  }

  behavior of "a drug barcode number"

  it should "give all three NDCs from UPC-A, EAN-13 and GTIN-14" in {
    val upc = Gtin.upc(Ten)
    List(upc, "0" + upc, "00" + upc, "]E0" + "0" + upc, Gtin.fourteen(Ten, 5))
      .foreach(c => read(c).ndcs shouldBe Forms)
    Forms.foreach(f => Watch.tenDigitForms(f) should contain(Ten))
  }

  it should "refuse a bad check digit" in {
    def spoil(code: String) = code.init + ((code.last.asDigit + 1) % 10)
    refused(spoil(Gtin.upc(Ten))).error should include("check digit")
    val u = refused(s"(01)${spoil(G)}(10)A1")
    u.error should include("check digit")
    u.lot shouldBe Some("A1")
  }

  it should "refuse a barcode that is not a US drug" in {
    refused(Gtin.checked("400638133393")).error should include("not a US drug")
    refused("]d201" + Gtin.checked("0950600013435") + "10A1").error should include("not a US drug")
  }

  behavior of "a typed NDC"

  it should "be read in every layout" in {
    read("0409-1234-01").ndcs shouldBe List("00409123401")
    read("50242-040-62").ndcs shouldBe List("50242004062")
    read("60575-4112-1").ndcs shouldBe List("60575411201")
    read("00409-1234-01").ndcs shouldBe List("00409123401")
    read("NDC 0409-1234-01").ndcs shouldBe List("00409123401")
    read(" 00409123401\r\n").ndcs shouldBe List("00409123401")
    read(Ten).ndcs shouldBe Forms
  }

  it should "be refused in plain words when it is not one" in {
    List("hello", "12345", "0409-12-1", "]d2", "   ", "123456789012345678", "(99x)").foreach { c =>
      val u = refused(c)
      u.error should not be empty
      u.hint should not be empty
    }
  }
