package medsignal.api.site

import java.time.LocalDate

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class WatchSpec extends AnyFlatSpec with Matchers:

  private def notice(
      number: String,
      product: String,
      rxcui: Option[String] = None,
      cls: String = "Class II"
  ) =
    Notice(
      number,
      rxcui,
      cls,
      "Ongoing",
      None,
      Some(product),
      Some("Lot A1"),
      None,
      LocalDate.parse("2026-01-01"),
      None,
      1,
      1,
      false,
      false
    )

  private def code(number: String, value: String, kind: String = "ndc11") =
    NoticeCode(number, kind, value, "product_description", "0591-2170-19", 4)

  private def line(name: Option[String] = None, ndc: Option[String] = None, rxcui: Option[String] = None) =
    FormularyRow(2, name, ndc, rxcui)

  behavior of "recalls"

  it should "find a recall by the product of an NDC, with the words that show it" in {
    val found = Watch.recalls(
      Seq(line(ndc = Some("00591217005"))),
      Seq(notice("D-1", "NDC 0591-2170-19"), notice("D-2", "Hand soap")),
      Seq(code("D-1", "00591217019"))
    )
    found.map(r => (r.recallNumber, r.why, r.quote.map(_.found))) shouldBe
      List(("D-1", Watch.ByNdc, Some("0591-2170-19")))
  }

  it should "find a code without dashes" in {
    Watch.recalls(
      Seq(line(ndc = Some("00591217019"))),
      Seq(notice("D-1", "x")),
      Seq(code("D-1", "0591217019", "ndc10"))
    ) should
      have size 1
  }

  it should "find a drug by its name as a whole word, whether or not the recall has an NDC" in {
    val found = Watch.recalls(
      Seq(line(name = Some("Metformin"))),
      Seq(notice("D-1", "metFORMIN suspension"), notice("D-2", "Metforminox")),
      Nil
    )
    found.map(r => (r.recallNumber, r.why, r.drugs, r.quote.map(_.found))) shouldBe
      List(("D-1", Watch.ByName, List("metformin"), Some("metFORMIN")))
  }

  it should "find a recall resolved to the drug's rxcui" in {
    Watch
      .recalls(Seq(line(rxcui = Some("6809"))), Seq(notice("D-1", "x", Some("6809"))), Nil)
      .map(_.why) shouldBe
      List(Watch.ByRxcui)
  }

  it should "list one recall once, with every drug it was found for, the most serious first" in {
    val found = Watch.recalls(
      Seq(line(name = Some("metformin")), line(name = Some("sitagliptin"))),
      Seq(notice("D-1", "sitagliptin and metformin"), notice("D-2", "metformin", cls = "Class I")),
      Nil
    )
    found.map(r => (r.recallNumber, r.drugs)) shouldBe
      List(("D-2", List("metformin")), ("D-1", List("metformin", "sitagliptin")))
  }

  // D-0279-2017 writes "Pyridoxine HCL"
  it should "find a drug whose salt the recall writes another way" in {
    val open = Seq(notice("D-0279-2017", "Pyridoxine HCL 100 mg/ml, (30 ML).  Compounded"))
    for name <- List("Pyridoxine Hydrochloride", "pyridoxine HCl", "Pyridoxine") do
      withClue(name)(
        Watch.recalls(Seq(line(name = Some(name))), open, Nil).map(_.recallNumber) shouldBe
          List("D-0279-2017")
      )
  }
