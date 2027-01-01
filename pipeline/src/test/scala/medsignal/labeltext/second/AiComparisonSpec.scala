package medsignal.labeltext.second

import java.sql.Timestamp

import medsignal.labeltext.labeled.{LabeledReaction, ReferenceLabelRef}
import medsignal.signals.group.TermGroups
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class AiComparisonSpec extends AnyFlatSpec with should.Matchers {

  private val Adr = "34084-4"
  private val Warnings = "43685-7"
  private val at = Timestamp.valueOf("2026-12-01 10:00:00")

  private val ref = ReferenceLabelRef("1", "set", 2, Seq(Adr, Warnings))

  private def finding(term: String, negated: Boolean = false, loinc: String = Adr, version: Int = 2) =
    AiFinding("set", version, loinc, term, negated, s"model: $term", 0, 5, "model-a", "low", 1, at)

  private def rule(term: String, negated: Boolean = false, loinc: String = Adr) =
    LabeledReaction("set", 2, term, "v1", loinc, s"rules: $term", 3, 9, negated)

  private def read(loinc: String, status: String = AiSectionRead.Read) =
    AiSectionRead(
      "set",
      2,
      loinc,
      "hash",
      "model-a",
      "low",
      1,
      status,
      None,
      1,
      0,
      Nil,
      0.01,
      0,
      Some(at),
      "run"
    )

  private def pairs(
      findings: Seq[AiFinding],
      rules: Seq[LabeledReaction],
      reads: Seq[AiSectionRead] = Seq(read(Adr)),
      groups: TermGroups = TermGroups(Map.empty),
      extracted: Set[(String, Int)] = Set("set" -> 2)
  ): Seq[AiPair] = AiComparison.pairs(Seq(ref), findings, rules, reads, groups, extracted)

  private def comparisons(ps: Seq[AiPair]): Seq[(String, String)] = ps.map(p => p.term -> p.comparison)

  "AiComparison" should "call a term the rules do not have ai_only, with the model's passage" in {
    val Seq(p) = pairs(Seq(finding("NAUSEA")), Nil): @unchecked
    p.comparison shouldBe AiComparison.AiOnly
    (p.rxcui, p.setId, p.version, p.passage, p.model, p.promptVersion) shouldBe
      (("1", "set", 2, "model: NAUSEA", "model-a", 1))
  }

  it should "keep a denied mention only the model found, marked negated" in {
    val Seq(p) = pairs(Seq(finding("NAUSEA", negated = true)), Nil): @unchecked
    (p.comparison, p.negated) shouldBe ((AiComparison.AiOnly, true))
  }

  it should "call a term both when the two agree" in {
    comparisons(pairs(Seq(finding("NAUSEA")), Seq(rule("NAUSEA")))) shouldBe
      Seq("NAUSEA" -> AiComparison.Both)
    comparisons(
      pairs(Seq(finding("RASH", negated = true)), Seq(rule("RASH", negated = true)))
    ) shouldBe Seq("RASH" -> AiComparison.Both)
  }

  it should "call a term negation_differs when one has it plain and the other denied" in {
    comparisons(pairs(Seq(finding("RASH", negated = true)), Seq(rule("RASH")))) shouldBe
      Seq("RASH" -> AiComparison.NegationDiffers)
    comparisons(pairs(Seq(finding("RASH")), Seq(rule("RASH", negated = true)))) shouldBe
      Seq("RASH" -> AiComparison.NegationDiffers)
  }

  it should "not hold a denial against a plain mention in a section the model has not read" in {
    pairs(Seq(finding("RASH", negated = true)), Seq(rule("RASH", loinc = Warnings))) shouldBe empty
  }

  it should "prefer a plain mention to a denied one across sections" in {
    val Seq(p) = pairs(
      Seq(finding("RASH", negated = true), finding("RASH", loinc = Warnings)),
      Seq(rule("RASH"))
    ): @unchecked
    (p.comparison, p.negated, p.loinc) shouldBe ((AiComparison.Both, false, Warnings))
  }

  it should "call a term rules_only, with the rules' passage, when the model read that section" in {
    val Seq(p) = pairs(Nil, Seq(rule("HEADACHE"))): @unchecked
    p.comparison shouldBe AiComparison.RulesOnly
    (p.passage, p.startOffset, p.endOffset, p.loinc) shouldBe (("rules: HEADACHE", 3, 9, Adr))
    (p.model, p.promptVersion, p.readAt) shouldBe (("model-a", 1, at))
  }

  it should "give no rules_only row for a section that was not read or whose answer failed" in {
    val rules = Seq(rule("HEADACHE", loinc = Warnings))
    pairs(Nil, rules) shouldBe empty
    pairs(Nil, rules, Seq(read(Warnings, AiSectionRead.Failed))) shouldBe empty
    pairs(Nil, rules, Seq(read(Warnings, AiSectionRead.Unread))) shouldBe empty
  }

  it should "give no row for a denial only the rules have" in {
    pairs(Nil, Seq(rule("HEADACHE", negated = true))) shouldBe empty
  }

  it should "compare terms by their group, so that a member is no disagreement" in {
    val groups = TermGroups.of(Seq("RASH ERYTHEMATOUS" -> "RASH"))
    comparisons(
      pairs(Seq(finding("RASH ERYTHEMATOUS")), Seq(rule("RASH")), groups = groups)
    ) shouldBe Seq("RASH" -> AiComparison.Both)
  }

  it should "compare nothing on a label the rules have not read" in {
    pairs(Seq(finding("NAUSEA")), Nil, extracted = Set.empty) shouldBe empty
  }

  it should "leave out findings of another version of the label" in {
    pairs(Seq(finding("NAUSEA", version = 1)), Nil) shouldBe empty
  }
}
