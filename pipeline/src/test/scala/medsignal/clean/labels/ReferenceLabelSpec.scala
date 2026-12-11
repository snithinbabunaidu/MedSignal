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

  private def brand(
      id: String,
      date: String,
      generic: Boolean = false,
      later: Boolean = false,
      modified: Boolean = false,
      versions: Int = 1
  ): SetSummary =
    SetSummary(
      id,
      "36437",
      true,
      true,
      versions,
      Date.valueOf(date),
      false,
      generic,
      later,
      modified,
      versions
    )

  behavior of "ReferenceLabel.choose among brand labels"

  it should "take a trade-named brand over a newer NDA label sold under the generic name" in {
    ReferenceLabel.choose(
      Seq(brand("capsules", "2026-10-02", generic = true), brand("zoloft", "2023-08-15"))
    ) shouldBe
      Some("zoloft")
  }

  it should "take the first biological product over a newer biosimilar" in {
    ReferenceLabel.choose(
      Seq(brand("amjevita", "2026-11-17", later = true), brand("humira", "2025-12-23"))
    ) shouldBe
      Some("humira")
  }

  it should "on the same date take the immediate-release form, then the longer history" in {
    ReferenceLabel.choose(
      Seq(brand("a-cr", "2025-02-07", modified = true), brand("b-ir", "2025-02-07"))
    ) shouldBe
      Some("b-ir")
    ReferenceLabel.choose(
      Seq(brand("a", "2025-12-23", versions = 4), brand("b", "2025-12-23", versions = 69))
    ) shouldBe
      Some("b")
  }

  it should "still take a newer extended-release label over an old immediate-release one" in {
    ReferenceLabel.choose(
      Seq(brand("old-ir", "2012-09-18"), brand("new-cr", "2025-02-07", modified = true))
    ) shouldBe
      Some("new-cr")
  }

  it should "not take a trade-named brand label far older than the newest brand label" in {
    ReferenceLabel.choose(
      Seq(brand("avelox-2009", "2009-10-25"), brand("injection", "2026-11-02", generic = true))
    ) shouldBe
      Some("injection")
  }

  it should "keep the most recent generic when there is no brand at all" in {
    val g = (id: String, d: String) => SetSummary(id, "1", false, true, 1, Date.valueOf(d))
    ReferenceLabel.choose(Seq(g("g1", "2021-01-01"), g("g2", "2023-06-01"))) shouldBe Some("g2")
  }

  behavior of "Title"

  private val zoloft =
    "These highlights do not include all the information needed to use ZOLOFT safely and " +
      "effectively. See full prescribing information for ZOLOFT.\nZOLOFT (sertraline hydrochloride) tablets, for " +
      "oral use\nInitial U.S. Approval: 1991"
  private val capsules = "These highlights do not include all the information needed to use SERTRALINE " +
    "HYDROCHLORIDE CAPSULES safely and effectively.\nSERTRALINE HYDROCHLORIDE capsules, for oral use\nInitial " +
    "U.S. Approval: 1991"
  private val amjevita =
    "These highlights do not include all the information needed to use AMJEVITA safely and " +
      "effectively.\nAMJEVITA® (adalimumab-atto) injection, for subcutaneous use\nInitial U.S. Approval: 2016"
  private val ryvk =
    "These highlights do not include all the information needed to use ADALIMUMAB-RYVK safely " +
      "and effectively.\nADALIMUMAB-RYVKinjection, for subcutaneous use\nInitial U.S. Approval: 2024"
  private val humira =
    "These highlights do not include all the information needed to use HUMIRA safely and " +
      "effectively.\nHUMIRA ® (adalimumab) injection, for subcutaneous use\nInitial U.S. Approval: 2002"
  private val ambienCr = "These highlights do not include all the information needed to use AMBIEN CR safely " +
    "and effectively.\nAMBIEN CR ®(zolpidem tartrate) extended-release tablets, for oral use, C-IV\nInitial " +
    "U.S. Approval: 1992"
  private val ambien =
    "These highlights do not include all the information needed to use AMBIEN safely and " +
      "effectively.\nAMBIEN ®(zolpidem tartrate) tablets, for oral use, C-IV\nInitial U.S. Approval: 1992"
  private val old = "ZOLOFT®\n(sertraline hydrochloride)\nTablets and Oral Concentrate"

  it should "read the product name and tell one named after the ingredient" in {
    Seq(zoloft, capsules, amjevita, ryvk, old, "Tegretol", null).map(Title.product) shouldBe
      Seq("ZOLOFT", "SERTRALINE", "AMJEVITA", "ADALIMUMAB", "ZOLOFT", "TEGRETOL", "")
    Title.isGenericNamed("SERTRALINE", "sertraline") shouldBe true
    Title.isGenericNamed("ADALIMUMAB", "adalimumab") shouldBe true
    Seq("ZOLOFT", "DIVALPROEX", "TEGRETOL", "").filter(Title.isGenericNamed(_, "sertraline")) shouldBe empty
    Title.isGenericNamed("RISPERDAL", "risperidone") shouldBe false
    Title.isGenericNamed("DIVALPROEX", "valproate") shouldBe false
  }

  it should "find later biological products" in {
    Seq(amjevita, ryvk).filterNot(Title.isLaterBiologic) shouldBe empty
    Seq(humira, zoloft, ambienCr, null).filter(Title.isLaterBiologic) shouldBe empty
  }

  it should "find extended-release forms but not delayed-release ones" in {
    Title.isModifiedRelease(ambienCr) shouldBe true
    Seq(ambien, zoloft, "DEPAKOTE (divalproex sodium) delayed-release tablets", null)
      .filter(Title.isModifiedRelease) shouldBe empty
  }
}
