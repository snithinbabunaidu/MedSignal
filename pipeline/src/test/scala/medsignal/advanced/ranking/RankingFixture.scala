package medsignal.advanced.ranking

import java.sql.Date

import scala.util.Random

import medsignal.advanced.classeffect.ClassEffectSettings
import medsignal.backtest.asof.SignalHistory
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.warnings.FdaWarning
import medsignal.signals.signal.Signal

/** A hand-made history of twelve pairs over 2016Q1 to 2022Q4. Class A has the drugs A1 and A2, class B has
  * B1.
  *
  * With a horizon of 8 quarters and training through 2019Q4, the last quarter being 2022Q4:
  *
  * | Pair   | First flagged | What happens                             | Label | Part    |
  * |:-------|:--------------|:-----------------------------------------|:------|:--------|
  * | A1, T1 | 2016Q1        | labeled from 2017Q1, 4 quarters later    | 1     | train   |
  * | A2, T1 | 2016Q1        | never labeled                            | 0     | train   |
  * | B1, T1 | 2016Q2        | labeled in 2019Q1, 11 quarters later     | 0     | train   |
  * | B1, T2 | 2017Q1        | FDA warning in 2018Q2, 5 quarters later  | 1     | train   |
  * | A1, T3 | never         | labeled from the first row               | none  | none    |
  * | A1, T4 | 2016Q3        | 100,000 cases in a later row             | 0     | train   |
  * | A2, T5 | 2018Q3        | FDA warning in 2018Q1, before the flag   | 0     | dropped |
  * | A1, T6 | 2020Q1        | labeled from 2021Q1                      | 1     | test    |
  * | A2, T6 | 2020Q2        | never labeled                            | 0     | test    |
  * | B1, T7 | 2020Q3        | never labeled                            | 0     | test    |
  * | B1, T8 | 2021Q3        | too recent: the window ends after 2022Q4 | 0     | dropped |
  * | A2, T9 | 2017Q2        | two cases in 2016Q4, not yet a candidate | 0     | train   |
  */
object RankingFixture {

  val A1: String = "101"
  val A2: String = "102"
  val B1: String = "201"

  val ClassA: String = "CLASS A"
  val ClassB: String = "CLASS B"

  val Unlabeled: String = "unlabeled"
  val Labeled: String = "labeled"
  val NoLabel: String = "no_label"

  val Horizon: Int = 8
  val TrainThrough: String = "2019Q4"
  val LastQuarter: String = "2022Q4"

  val Formulary: Seq[FormularyDrug] = Seq(
    FormularyDrug(A1, "drug a1", ClassA, "test"),
    FormularyDrug(A2, "drug a2", ClassA, "test"),
    FormularyDrug(B1, "drug b1", ClassB, "test")
  )

  /** The member rule of the class-effect task as the brief states it: unlabeled candidates. */
  val Rule: ClassEffectSettings =
    ClassEffectSettings(minDrugs = 2, countNoLabel = false, excludeClasses = Seq.empty)

  /** A history row. With ten cases its table passes the screen; with two it does not. */
  def row(
      rxcui: String,
      term: String,
      asOf: String,
      status: String,
      a: Long = 10L,
      rorLower: Double = 3.0,
      score: Double = 1.0
  ): SignalHistory =
    SignalHistory(
      rxcui,
      term,
      asOf,
      a,
      b = 90L,
      c = 100L,
      d = 9800L,
      prr = 9.9,
      chiSquare = 70.0,
      ror = 10.9,
      rorLower = rorLower,
      rorUpper = 21.0,
      seriousShare = 0.5,
      growth4q = 0.25,
      score = score,
      firstFlaggedQuarter = None,
      indicationFlag = true,
      spikeFlag = false,
      labeledStatus = status,
      decidingSetId = None,
      decidingVersion = None,
      passage = None,
      sectionsSearched = Seq.empty,
      triageStatus = Signal.Open
    )

  /** The rows that make (A1, T6) a positive of the test set. */
  val LabeledInTestYears: Seq[SignalHistory] = Seq(row(A1, "T6", "2021Q1", Labeled))

  /** Everything else. */
  val HistoryWithoutTestPositive: Seq[SignalHistory] = Seq(
    row(A1, "T1", "2016Q1", Unlabeled, rorLower = 9.0, score = 4.0),
    row(A1, "T1", "2016Q2", Unlabeled),
    row(A1, "T1", "2017Q1", Labeled),
    row(A1, "T1", LastQuarter, Labeled),
    row(A2, "T1", "2016Q1", Unlabeled, rorLower = 2.0, score = 5.0),
    row(A2, "T1", "2016Q2", Unlabeled),
    row(B1, "T1", "2016Q2", Unlabeled, rorLower = 2.5),
    row(B1, "T1", "2019Q1", Labeled),
    row(B1, "T2", "2017Q1", Unlabeled, rorLower = 8.0, score = 3.0),
    row(A1, "T3", "2016Q1", Labeled),
    row(A1, "T3", "2016Q2", Labeled),
    row(A1, "T4", "2016Q3", Unlabeled),
    row(A1, "T4", "2018Q1", Unlabeled, a = 100000L),
    row(A2, "T5", "2018Q3", Unlabeled),
    row(A1, "T6", "2020Q1", Unlabeled, rorLower = 9.5, score = 2.0),
    row(A2, "T6", "2020Q2", Unlabeled, rorLower = 2.2, score = 6.0),
    row(B1, "T7", "2020Q3", Unlabeled, rorLower = 2.8, score = 1.5),
    row(B1, "T8", "2021Q3", Unlabeled),
    row(A2, "T9", "2016Q4", Unlabeled, a = 2L),
    row(A2, "T9", "2017Q2", Unlabeled, rorLower = 2.1)
  )

  val History: Seq[SignalHistory] = HistoryWithoutTestPositive ++ LabeledInTestYears

  def warning(id: String, scope: String, target: String, terms: Seq[String], date: String): FdaWarning =
    FdaWarning(id, scope, target, terms, Date.valueOf(date), s"https://example.org/$id")

  val Warnings: Seq[FdaWarning] = Seq(
    warning("W1", FdaWarning.Drug, B1, Seq("T2"), "2018-05-10"),
    warning("W2", FdaWarning.Drug, A2, Seq("T5"), "2018-01-15")
  )

  /** 200 examples in which `rorLower` separates the classes: every example above 14 is a positive, 59 in all.
    * The other features are noise from a fixed seed. `score` follows `rorLower` with noise, so the baseline
    * ranks well but not perfectly.
    */
  val Separable: Seq[RankingExample] = {
    val random = new Random(7200L)
    (0 until 200).map { i =>
      val rorLower = i.toDouble / 10.0
      RankingExample(
        rxcui = s"drug $i",
        term = "T",
        quarter = if (i % 2 == 0) "2016Q1" else "2020Q1",
        logCases = 1.0 + random.nextDouble() * 5.0,
        prr = 1.0 + random.nextDouble() * 3.0,
        chiSquare = 1.5 + random.nextDouble() * 4.0,
        rorLower = rorLower,
        seriousShare = random.nextDouble(),
        growth4q = random.nextDouble() - 0.5,
        indicationFlag = if (random.nextBoolean()) 1.0 else 0.0,
        spikeFlag = if (random.nextBoolean()) 1.0 else 0.0,
        classPeers = random.nextInt(3).toDouble,
        score = rorLower + (random.nextDouble() - 0.5) * 8.0,
        label = if (rorLower > 14.0) 1.0 else 0.0
      )
    }
  }
}
