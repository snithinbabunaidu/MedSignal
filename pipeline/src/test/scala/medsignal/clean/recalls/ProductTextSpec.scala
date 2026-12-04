package medsignal.clean.recalls

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ProductTextSpec extends AnyFlatSpec with should.Matchers {

  behavior of "ProductText.candidates"

  it should "take the text before the first comma" in {
    val text =
      "Metformin Hydrochloride Extended-Release Tablets, USP, 500 mg, 100-count bottles, NDC 0000-0000-01"
    ProductText.candidates(text).headOption shouldBe Some("Metformin Hydrochloride Extended-Release Tablets")
  }

  it should "take the text before the first digit" in {
    ProductText.candidates("Zolpidem Tartrate 10 mg tablets") should contain("Zolpidem Tartrate")
  }

  it should "take the text before the first opening parenthesis" in {
    ProductText.candidates("Invokamet (canagliflozin and metformin HCl) tablets, 50 mg") should contain(
      "Invokamet"
    )
  }

  it should "return nothing for an empty description" in {
    ProductText.candidates("") shouldBe empty
    ProductText.candidates("   ") shouldBe empty
  }

  it should "not repeat a candidate" in {
    val found = ProductText.candidates("Lisinopril tablets")
    found shouldBe Seq("Lisinopril tablets")
  }

  it should "drop candidates longer than 80 characters" in {
    val long = "A" * 81
    ProductText.candidates(s"$long, 5 mg") shouldBe empty
    ProductText.candidates(s"Aspirin (${"x" * 90}), 5 mg") shouldBe Seq("Aspirin")
  }

  it should "keep the order comma, digit, parenthesis" in {
    ProductText.candidates("Brand (generic) 5 mg, tablets") shouldBe Seq(
      "Brand (generic) 5 mg",
      "Brand (generic)",
      "Brand"
    )
  }
}
