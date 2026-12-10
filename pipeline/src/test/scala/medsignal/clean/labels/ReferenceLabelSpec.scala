package medsignal.clean.labels

import java.sql.Date

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ReferenceLabelSpec extends AnyFlatSpec with should.Matchers {

  private def set(
      id: String,
      brand: Boolean,
      date: String,
      single: Boolean = true,
      local: Boolean = false
  ): SetSummary =
    SetSummary(id, "6809", brand, single, 1, Date.valueOf(date), local)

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

  it should "let a systemic label win over a newer local one, brand or not" in {
    ReferenceLabel.choose(
      Seq(set("drops", true, "2026-01-26", local = true), set("tablets", false, "2020-01-01"))
    ) shouldBe Some("tablets")
  }

  it should "still prefer the brand among systemic labels" in {
    ReferenceLabel.choose(
      Seq(
        set("drops", true, "2026-01-26", local = true),
        set("avelox", true, "2011-12-15"),
        set("generic", false, "2026-11-27")
      )
    ) shouldBe Some("avelox")
  }

  it should "fall back to local labels when there is no systemic one" in {
    ReferenceLabel.choose(
      Seq(set("otic", false, "2026-09-16", local = true), set("ocuflox", true, "2025-01-09", local = true))
    ) shouldBe Some("ocuflox")
  }

  behavior of "Route.isLocal"

  it should "read local routes from DailyMed titles" in {
    Seq(
      "These highlights do not include all the information needed to use VIGAMOX safely and effectively. " +
        "VIGAMOX (moxifloxacin ophthalmic solution), for topical ophthalmic use Initial U.S. Approval: 1999",
      "Ofloxacin Otic Solution 0.3%",
      "Cleocin T (clindamycin phosphate topical solution, USP) (clindamycin phosphate topical gel)",
      "XACIATO (clindamycin phosphate) vaginal gel Initial U.S. Approval: 2021",
      "Clindamycin Phosphate Vaginal Cream, USP",
      "Hydrocortisone Ointment 1%"
    ).foreach(t => withClue(t)(Route.isLocal(t) shouldBe true))
  }

  it should "treat oral, injected, inhaled, rectal and unnamed routes as systemic" in {
    Seq(
      "These highlights do not include all the information needed to use AVELOX safely and effectively. " +
        "Initial U.S. Approval: 1999",
      "JARDIANCE (empagliflozin tablets), for oral use Initial U.S. Approval: 2014",
      "CLEOCIN HCl clindamycin hydrochloride capsules, USP",
      "CLINDAMYCIN PHOSPHATE IN SODIUM CHLORIDE injection, for intravenous use",
      "Acetaminophen Suppositories 650 mg",
      "Fluticasone propionate inhalation aerosol",
      "Nicotine transdermal system",
      "Gabapentin softgel capsules",
      "",
      null
    ).foreach(t => withClue(String.valueOf(t))(Route.isLocal(t) shouldBe false))
  }

  it should "ignore route words after the approval line" in {
    Route.isLocal(
      "DRUG tablets, for oral use Initial U.S. Approval: 2001 WARNING: do not use with topical gel"
    ) shouldBe
      false
  }
}
