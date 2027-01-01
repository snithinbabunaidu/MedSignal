package medsignal.api.purchases

import java.time.LocalDate

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class PurchaseFileSpec extends AnyFlatSpec with Matchers:

  private val today = LocalDate.of(2026, 12, 31)
  private def read(text: String) = PurchaseFile.read(text, today)
  private def reason(text: String) = read(text).errors.head.reason

  behavior of "a purchase file"

  it should "map wholesaler column names, ignore the others and name them back" in {
    val file = read(
      "Invoice Number,Invoice Date,Item NDC,Product,Lot Number,Qty,Wholesaler,Unit Price\n" +
        "A1,1/5/2026,0591-2170-19,ATORVASTATIN TAB 10MG,AB12,\"1,000\",McK,3.20\n"
    )
    file.errorCount shouldBe 0
    file.mapping.map(m => m.field -> m.column) should contain allOf (
      "ndc" -> "Item NDC",
      "name" -> "Product",
      "date" -> "Invoice Date",
      "invoice" -> "Invoice Number"
    )
    file.ignored shouldBe List("Unit Price")
    val row = file.rows.head
    (row.ndc, row.lot, row.purchasedOn, row.quantity, row.supplier) shouldBe (
      Some("00591217019"),
      Some("AB12"),
      Some(LocalDate.of(2026, 1, 5)),
      Some(BigDecimal(1000)),
      Some("McK")
    )
  }

  it should "read every dashed form, 11 digits, and Excel's text formula" in {
    val file =
      read("NDC\n0002-3227-30\n50242-040-62\n60505-0247-1\n00591-2170-19\n00591217019\n=\"00002322730\"\n")
    file.rows.flatMap(_.ndc) shouldBe Vector(
      "00002322730",
      "50242004062",
      "60505024701",
      "00591217019",
      "00591217019",
      "00002322730"
    )
  }

  it should "refuse what a spreadsheet damaged, with the line and the reason" in {
    val file = read("NDC,Description\n5.0E+10,A\n591217019,B\n0591217019,C\n591217019.0,D\n,\n,E\n")
    file.errors.map(_.line) shouldBe List(2, 3, 4, 5)
    file.errors.head.reason should include("spreadsheet")
    file.errors(1).reason should include("dropped zeros")
    file.errors(2).reason should include("10 digits")
    file.rows.map(_.name) shouldBe Vector(Some("E"))
  }

  it should "refuse unreadable dates, lots, quantities and short lines" in {
    reason("NDC,Date\n00591217019,13/01/2026\n") should include("not a date")
    reason("NDC,Date\n00591217019,46000\n") should include("not a date")
    reason("NDC,Date\n00591217019,2027-03-01\n") should include("future")
    reason("NDC,Lot\n00591217019,1.2E+12\n") should include("spreadsheet")
    reason("NDC,Qty\n00591217019,two\n") should include("quantity")
    reason("NDC,Lot\n00591217019\n") should include("fields")
    reason("NDC,Description\n,\n00591217019,x,extra\n") should include("fields")
  }

  it should "refuse a file with patient columns and keep none of it" in {
    for header <- List("Patient Name", "MRN", "DOB", "SSN", "Prescriber", "PatientID", "Date of Birth") do
      val file = read(s"NDC,$header\n00591217019,x\n")
      file.rows shouldBe empty
      file.errors.head.reason should include("patient data")
  }

  it should "explain a missing NDC column, another separator and an Excel file" in {
    reason("Description\nx\n") should include("no NDC column")
    reason("NDC;Lot\n1;2\n") should include("commas")
    reason("PK\u0003\u0004") should include("Excel")
    reason("NDC,NDC\n00591217019,00591217019\n") should include("twice")
  }

  it should "leave salts and forms off a drug's name, but never down to a bare cation" in {
    import SiteImpact.drugNames
    drugNames("ATORVASTATIN CALCIUM TAB 10MG 90") shouldBe List("ATORVASTATIN")
    drugNames("Metoprolol tartrate, 25 mg") shouldBe List("Metoprolol")
    drugNames("HYDROmorphone HCl Injection 2MG") shouldBe List("HYDROmorphone")
    drugNames("Hydromorphone Hydrochloride Injection, USP 2 mg") shouldBe List("Hydromorphone")
    for kept <- List("Sodium Chloride", "Potassium Chloride", "Calcium Gluconate", "Magnesium Sulfate") do
      drugNames(s"$kept Injection 1GM") shouldBe List(kept)
    drugNames("0.9% SODIUM CHLORIDE") shouldBe List("0.9% SODIUM CHLORIDE")
    drugNames("D5W 1000ML") shouldBe List("D5W 1000ML")
  }

  it should "read a brand and the generic in brackets, and no other brackets" in {
    import SiteImpact.drugNames
    drugNames("PROTONIX I.V. (pantoprazole sodium) 40MG") shouldBe List("PROTONIX", "pantoprazole")
    drugNames("Ondansetron (Preservative Free) 4MG") shouldBe List("Ondansetron")
    drugNames("Ondansetron 4MG (Acme Labs)") shouldBe List("Ondansetron")
  }
