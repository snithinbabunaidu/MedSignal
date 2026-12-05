package medsignal.clean.labels

import java.sql.Date

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ReferenceLabelSpec extends AnyFlatSpec with should.Matchers {

  private def set(id: String, brand: Boolean, date: String, single: Boolean = true): SetSummary =
    SetSummary(id, "6809", brand, single, 1, Date.valueOf(date))

  behavior of "ReferenceLabel.choose"

  it should "let a brand win over a newer generic" in {
    ReferenceLabel.choose(Seq(set("generic", false, "2024-01-01"), set("brand", true, "2020-01-01"))) shouldBe
      Some("brand")
  }

  it should "take the most recent generic when there is no brand" in {
    ReferenceLabel.choose(Seq(set("g1", false, "2021-01-01"), set("g2", false, "2023-06-01"))) shouldBe Some(
      "g2"
    )
  }

  it should "take the most recent of several brands" in {
    ReferenceLabel.choose(Seq(set("b1", true, "2021-01-01"), set("b2", true, "2022-01-01"))) shouldBe Some(
      "b2"
    )
  }

  it should "break ties on setId" in {
    ReferenceLabel.choose(Seq(set("b", false, "2023-01-01"), set("a", false, "2023-01-01"))) shouldBe Some(
      "a"
    )
  }

  it should "never choose a combination label" in {
    ReferenceLabel.choose(Seq(set("combo", true, "2024-01-01", single = false))) shouldBe None
    ReferenceLabel.choose(
      Seq(set("combo", true, "2024-01-01", single = false), set("g", false, "2019-01-01"))
    ) shouldBe
      Some("g")
  }

  it should "give None for no candidates" in {
    ReferenceLabel.choose(Nil) shouldBe None
  }
}
