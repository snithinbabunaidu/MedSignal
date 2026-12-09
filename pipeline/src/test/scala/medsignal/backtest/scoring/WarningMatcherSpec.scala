package medsignal.backtest.scoring

import medsignal.common.SparkTestSession
import medsignal.raw.reference.warnings.FdaWarning
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class WarningMatcherSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import BacktestFixture._
  import spark.implicits._

  private def pairs(warnings: FdaWarning*): Set[(String, String, String)] =
    WarningMatcher.pairsOf(warnings, Formulary).map(p => (p.warningId, p.rxcui, p.term)).toSet

  behavior of "WarningMatcher"

  it should "expand class scope to every drug of the class" in {
    pairs(W1) shouldBe Set(
      ("W1", Cana, "KETOACIDOSIS"),
      ("W1", Dapa, "KETOACIDOSIS"),
      ("W1", Empa, "KETOACIDOSIS")
    )
  }

  it should "match the class ignoring case and surrounding spaces" in {
    pairs(W1.copy(target = "  sglt2 INHIBITOR ")).map(_._2) shouldBe Set(Cana, Dapa, Empa)
  }

  it should "match drug scope by rxcui" in {
    pairs(W3) shouldBe Set(("W3", Metformin, "LACTIC ACIDOSIS"))
  }

  it should "never match a drug-scope target against a class name, nor a class target against an rxcui" in {
    pairs(W1.copy(scope = FdaWarning.Drug)) shouldBe empty
    pairs(W3.copy(scope = FdaWarning.Class)) shouldBe empty
    pairs(W3.copy(scope = "other")) shouldBe empty
  }

  it should "give one pair per term, upper-cased and trimmed" in {
    pairs(W2) shouldBe Set(("W2", Warfarin, "CALCIPHYLAXIS"), ("W2", Warfarin, "SKIN NECROSIS"))
    pairs(W2.copy(terms = Seq(" skin necrosis ", "Skin Necrosis", ""))) shouldBe Set(
      ("W2", Warfarin, "SKIN NECROSIS")
    )
  }

  it should "give no pairs for an unknown target" in {
    pairs(W4) shouldBe empty
  }

  it should "give the same pairs from the tables" in {
    WarningMatcher.pairs(Warnings.toDS(), Formulary.toDS()).collect().toSet shouldBe
      WarningMatcher.pairsOf(Warnings, Formulary).toSet
    WarningMatcher.pairsOf(Warnings, Formulary).length shouldBe 6
  }
}
