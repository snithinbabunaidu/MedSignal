package medsignal.backtest.asof

import java.sql.Date

import medsignal.clean.casedetail.{CaseDrug, CaseIndication, CaseOutcome, CaseReaction}
import medsignal.clean.cases.Case
import medsignal.clean.labels.LabelVersion
import medsignal.labeltext.labeled.LabeledReaction
import medsignal.labeltext.sentences.Loinc
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug

/** Sixty cases over the four quarters of 2020, fifteen a quarter.
  *
  * Drug D1 is in cases 1 to 3, 16 to 18, 31 to 36 and 46 to 51; every other case has drug D2. Reaction T1 is
  * in cases 4, 5, 16, 19, 31 to 34, 46 to 48 and 52; every other case has a headache.
  *
  * So D1 with T1 has, as of each quarter:
  *   - 2020Q1: a = 0
  *   - 2020Q2: a = 1, b = 5, c = 3, d = 21, under the minimum of three cases
  *   - 2020Q3: a = 5, b = 7, c = 3, d = 30, which passes the screen
  *   - 2020Q4: a = 8, b = 10, c = 4, d = 38
  *
  * The label of D1 has two versions: the first, effective 2020-02-01, does not list T1; the second, effective
  * 2020-11-15, does.
  */
object AsOfFixture {

  val D1: String = "111"
  val D2: String = "222"
  val T1: String = "TORSADE DE POINTES"
  val Headache: String = "HEADACHE"

  val Quarters2020: Seq[String] = Seq("2020Q1", "2020Q2", "2020Q3", "2020Q4")

  private def quarter(caseid: Long): String = Quarters2020(((caseid - 1L) / 15L).toInt)

  private val withD1: Set[Long] = ((1L to 3L) ++ (16L to 18L) ++ (31L to 36L) ++ (46L to 51L)).toSet
  private val withT1: Set[Long] = (Seq(4L, 5L, 16L, 19L, 52L) ++ (31L to 34L) ++ (46L to 48L)).toSet

  val Formulary: Seq[FormularyDrug] =
    Seq(FormularyDrug(D1, "drug one", "Class", "test"), FormularyDrug(D2, "drug two", "Class", "test"))

  val Cases: Seq[Case] =
    (1L to 60L).map(id =>
      Case(id, id * 10L, 1, quarter(id), None, dateIsPartial = false, None, None, None, None)
    )

  val CaseDrugs: Seq[CaseDrug] = (1L to 60L).map(id => CaseDrug(id, if (withD1(id)) D1 else D2, "PS"))

  val CaseReactions: Seq[CaseReaction] =
    (1L to 60L).map(id => CaseReaction(id, if (withT1(id)) T1 else Headache))

  val CaseOutcomes: Seq[CaseOutcome] =
    Seq(CaseOutcome(31L, "HO"), CaseOutcome(32L, "HO"), CaseOutcome(46L, "DE"))

  val CaseIndications: Seq[CaseIndication] =
    Seq(CaseIndication(1L, D1, "ARRHYTHMIA"), CaseIndication(20L, D2, "PAIN"))

  private def version(n: Int, effective: String): LabelVersion =
    LabelVersion(
      "set1",
      n,
      D1,
      Date.valueOf(effective),
      isBrand = true,
      isSingleIngredient = true,
      isReference = true
    )

  val LabelVersions: Seq[LabelVersion] = Seq(version(1, "2020-02-01"), version(2, "2020-11-15"))

  val Sections: Seq[LabelSection] = LabelVersions.map(v =>
    LabelSection(
      v.setId,
      v.version,
      v.effectiveDate.toString,
      "Drug One",
      Seq("DRUG ONE"),
      isBrand = true,
      Loinc.AdverseReactions,
      None,
      "text"
    )
  )

  val Extractor: String = "v-test"

  val T1Passage: String = "Torsade de pointes has been reported."

  val Reactions: Seq[LabeledReaction] = Seq(
    LabeledReaction(
      "set1",
      1,
      Headache,
      Extractor,
      Loinc.AdverseReactions,
      "Headache was reported.",
      0,
      22,
      negated = false
    ),
    LabeledReaction(
      "set1",
      2,
      Headache,
      Extractor,
      Loinc.AdverseReactions,
      "Headache was reported.",
      0,
      22,
      negated = false
    ),
    LabeledReaction(
      "set1",
      2,
      T1,
      Extractor,
      Loinc.AdverseReactions,
      T1Passage,
      30,
      30 + T1Passage.length,
      negated = false
    )
  )

  val Extracted: Set[(String, Int)] = Set(("set1", 1), ("set1", 2))

  val FirstQuarter: String = "2020Q1"
}
