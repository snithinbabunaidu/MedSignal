package medsignal.raw.rxnorm

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RxConsoParserSpec extends AnyFlatSpec with should.Matchers {

  // real lines of RXNCONSO.RRF
  private val ingredient =
    "1373458|ENG||||||5082785|5082785|1373458||RXNORM|IN|1373458|canagliflozin||N|4096|"
  private val label =
    "1373469|ENG||||||12822078|12822078|1373469||MTHSPL|DP|50458-140|CANAGLIFLOZIN 100 mg ORAL TABLET, FILM COATED [INVOKANA]||N|4096|"

  /** A line with the given `RXCUI`, `TTY` and `STR`; the other fields as in a real line. */
  private def line(rxcui: String, tty: String, str: String): String =
    s"$rxcui|ENG||||||5082785|5082785|$rxcui||RXNORM|$tty|$rxcui|$str||N|4096|"

  behavior of "RxConsoParser"

  it should "parse a real line to rxcui, tty, name, sab" in {
    RxConsoParser.parse(ingredient) shouldBe Right(RxNormName("1373458", "IN", "canagliflozin", "RXNORM"))
    RxConsoParser.parse(label) shouldBe Right(
      RxNormName("1373469", "DP", "CANAGLIFLOZIN 100 mg ORAL TABLET, FILM COATED [INVOKANA]", "MTHSPL")
    )
  }

  it should "keep a double quote in the name" in {
    val name = """sodium chloride 0.9 % "normal saline" Injectable Solution"""
    RxConsoParser.parse(line("313002", "SY", name)).map(_.name) shouldBe Right(name)
    RxConsoParser.parse(line("313002", "SY", "\"quoted from the start\"")).map(_.name) shouldBe
      Right("\"quoted from the start\"")
  }

  it should "keep braces, commas and spaces in the name exactly as written" in {
    val name = " {6 (azithromycin 250 MG Oral Tablet) } Pack, 1 count "
    RxConsoParser.parse(line("749783", "GPCK", name)).map(_.name) shouldBe Right(name)
  }

  it should "reject a line with 5 fields" in {
    RxConsoParser.parse("1373463|ENG|RXNORM|SCD|canagliflozin 100 MG Oral Tablet|") shouldBe
      Left("expected 18 fields, found 5")
  }

  it should "reject a line with too many fields" in {
    RxConsoParser.parse(ingredient + "extra|") shouldBe Left("expected 18 fields, found 19")
  }

  it should "reject an empty line" in {
    RxConsoParser.parse("") shouldBe Left("expected 18 fields, found 1")
  }

  it should "reject an empty STR" in {
    RxConsoParser.parse(line("1373458", "IN", "")) shouldBe Left("missing STR")
  }

  it should "report every missing field of a line at once" in {
    RxConsoParser.parse(line("", "", "canagliflozin")) shouldBe Left("missing RXCUI; missing TTY")
  }

  it should "handle the trailing pipe" in {
    // with the closing pipe counted as a field, a real line would have 19
    ingredient should endWith("|")
    RxConsoParser.parse(ingredient).isRight shouldBe true
    RxConsoParser.parse(ingredient.stripSuffix("|")) shouldBe RxConsoParser.parse(ingredient)
    RxConsoParser.parse(ingredient + "\r") shouldBe RxConsoParser.parse(ingredient)
  }

  it should "give the same result from a parser built for one partition" in {
    val parse = RxConsoParser.parser()
    Seq(ingredient, label, "too|short|").foreach(l => parse(l) shouldBe RxConsoParser.parse(l))
  }

  it should "name the 18 columns of the file" in {
    RxConsoParser.Columns should have length 18
    ingredient.stripSuffix("|").split("\\|", -1) should have length 18
  }

  behavior of "RxRelParser"

  it should "parse a real line to rxcui1, rxcui2 and rela" in {
    RxRelParser.parse("1373458||CUI|RN|1373464||CUI|tradename_of|37252073||RXNORM|||||4096|") shouldBe
      Right(RxRel("1373458", "1373464", "tradename_of"))
  }

  it should "accept a real line that relates two names and has no concept identifiers" in {
    RxRelParser.parse(
      "|2596370|AUI|RO||13063595|AUI|has_inactive_ingredient|165732080||MTHSPL|||||4096|"
    ) shouldBe
      Right(RxRel("", "", "has_inactive_ingredient"))
  }

  it should "reject a line with 5 fields" in {
    RxRelParser.parse("1373458||CUI|RO|1373459|") shouldBe Left("expected 16 fields, found 5")
  }
}
