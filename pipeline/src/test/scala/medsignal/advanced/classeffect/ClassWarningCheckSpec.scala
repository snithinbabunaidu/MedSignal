package medsignal.advanced.classeffect

import medsignal.common.SparkTestSession
import medsignal.raw.reference.warnings.FdaWarning
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ClassWarningCheckSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import ClassEffectFixture._
  import spark.implicits._

  private val First: Seq[(String, String, String)] = Seq((Sglt2, T1, Q2))

  private def check(warnings: FdaWarning*): Seq[ClassWarningResult] =
    ClassWarningCheck.checkAll(First, warnings, Formulary)

  behavior of "ClassWarningCheck"

  it should "count a class warning flagged two quarters early" in {
    val results = check(warning("W1", FdaWarning.Class, Sglt2, Seq(T1), "2020-11-15"))

    results shouldBe Seq(
      ClassWarningResult("W1", Sglt2, T1, "2020Q4", Some(Q2), Some(2), flaggedBefore = true)
    )
    ClassWarningCheck.flaggedBefore(results) shouldBe 1
  }

  it should "not count a flag in the quarter of the warning as before" in {
    val results = check(warning("W1", FdaWarning.Class, Sglt2, Seq(T1), "2020-05-20"))

    results.map(r => (r.warningQuarter, r.leadQuarters, r.flaggedBefore)) shouldBe Seq((Q2, Some(0), false))
    ClassWarningCheck.flaggedBefore(results) shouldBe 0
  }

  it should "give a negative lead for a flag after the warning" in {
    check(warning("W1", FdaWarning.Class, Sglt2, Seq(T1), "2019-12-01"))
      .map(r => (r.leadQuarters, r.flaggedBefore)) shouldBe Seq((Some(-2), false))
  }

  it should "ignore drug-scope warnings" in {
    check(warning("W2", FdaWarning.Drug, S1, Seq(T1), "2020-11-15")) shouldBe empty
    check(warning("W2", FdaWarning.Drug, Sglt2, Seq(T1), "2020-11-15")) shouldBe empty
  }

  it should "match the class and the terms ignoring case and surrounding spaces" in {
    check(
      warning("W1", "Class", "  sglt2 ", Seq(" ketoacidosis ", "KETOACIDOSIS", ""), "2020-11-15")
    ) shouldBe
      Seq(ClassWarningResult("W1", Sglt2, T1, "2020Q4", Some(Q2), Some(2), flaggedBefore = true))
  }

  it should "give one row per term and flag the warning when any term was early" in {
    val results = check(warning("W1", FdaWarning.Class, Sglt2, Seq(T2, T1), "2020-11-15"))

    results.map(r => (r.term, r.firstFlaggedQuarter)) shouldBe Seq((T2, None), (T1, Some(Q2)))
    ClassWarningCheck.perWarning(results).map(r => (r.term, r.flaggedBefore)) shouldBe Seq((T1, true))
    ClassWarningCheck.flaggedBefore(results) shouldBe 1
  }

  it should "report a warning that was never flagged, also for a class not on the formulary" in {
    val results = check(
      warning("W3", FdaWarning.Class, Other, Seq(T1), "2020-11-15"),
      warning("W4", FdaWarning.Class, "Unknown class", Seq(T1), "2020-11-15")
    )

    results shouldBe Seq(
      ClassWarningResult("W3", Other, T1, "2020Q4", None, None, flaggedBefore = false),
      ClassWarningResult("W4", "Unknown class", T1, "2020Q4", None, None, flaggedBefore = false)
    )
    ClassWarningCheck.perWarning(results).map(_.warningId) shouldBe Seq("W3", "W4")
    ClassWarningCheck.flaggedBefore(results) shouldBe 0
  }

  it should "find through the history a class signal that is labeled today" in {
    val counts = ClassCounts.byQuarter(
      Cases.toDS(),
      CaseDrugs.toDS(),
      CaseReactions.toDS(),
      Formulary.toDS(),
      ReactionTotals.toDS(),
      QuarterTotals.toDS()
    )
    val today = Seq(signal(S1, T1, Labeled), signal(S2, T1, Labeled))
    val past = Seq(
      history(S1, T1, Q3, Unlabeled),
      history(S2, T1, Q3, Unlabeled),
      history(S1, T1, "2020Q4", Labeled),
      history(S2, T1, "2020Q4", Labeled)
    )

    ClassEffects.current(today.toDS(), Formulary.toDS(), counts, Rule).collect() shouldBe empty
    val first = ClassEffects.firstFlagged(past.toDS(), Formulary.toDS(), counts, Rule)
    val results = ClassWarningCheck.check(
      first,
      Seq(warning("W1", FdaWarning.Class, Sglt2, Seq(T1), "2021-02-01")).toDS(),
      Formulary.toDS()
    )
    results shouldBe Seq(
      ClassWarningResult("W1", Sglt2, T1, "2021Q1", Some(Q3), Some(2), flaggedBefore = true)
    )
  }
}
