package medsignal.backtest.scoring

import java.sql.Date

import medsignal.backtest.asof.SignalHistory
import medsignal.labeltext.labeled.LabeledStatus
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.warnings.FdaWarning
import medsignal.signals.signal.Signal

/** Four warnings, a formulary of three SGLT2 drugs and two others, and history rows made by hand. */
object BacktestFixture {

  val Cana: String = "1373458"
  val Dapa: String = "1488564"
  val Empa: String = "1545653"
  val Warfarin: String = "11289"
  val Metformin: String = "6809"

  val Formulary: Seq[FormularyDrug] = Seq(
    FormularyDrug(Cana, "canagliflozin", "SGLT2 inhibitor", "test"),
    FormularyDrug(Dapa, "dapagliflozin", "SGLT2 inhibitor", "test"),
    FormularyDrug(Empa, "empagliflozin", "SGLT2 inhibitor", "test"),
    FormularyDrug(Warfarin, "warfarin", "Anticoagulant", "test"),
    FormularyDrug(Metformin, "metformin", "Biguanide", "test")
  )

  private def warning(
      id: String,
      scope: String,
      target: String,
      terms: Seq[String],
      date: String
  ): FdaWarning =
    FdaWarning(id, scope, target, terms, Date.valueOf(date), s"https://example.org/$id")

  /** W1: a class warning. W2: a drug, two terms. W3: a drug whose pair is always labeled. W4: not on the
    * formulary.
    */
  val W1: FdaWarning = warning("W1", FdaWarning.Class, "SGLT2 inhibitor", Seq("KETOACIDOSIS"), "2015-05-15")
  val W2: FdaWarning =
    warning("W2", FdaWarning.Drug, Warfarin, Seq("CALCIPHYLAXIS", "SKIN NECROSIS"), "2017-05-16")
  val W3: FdaWarning = warning("W3", FdaWarning.Drug, Metformin, Seq("LACTIC ACIDOSIS"), "2016-04-08")
  val W4: FdaWarning = warning("W4", FdaWarning.Drug, "999999", Seq("RASH"), "2018-01-10")

  val Warnings: Seq[FdaWarning] = Seq(W1, W2, W3, W4)

  /** A history row. With ten cases it passes the screen; with two it does not. */
  def row(
      rxcui: String,
      term: String,
      quarter: String,
      status: String,
      a: Long = 10L,
      score: Double = 1.0
  ): SignalHistory =
    SignalHistory(
      rxcui,
      term,
      quarter,
      a,
      b = 90L,
      c = 100L,
      d = 9800L,
      prr = 9.9,
      chiSquare = 70.0,
      ror = 10.9,
      rorLower = 5.5,
      rorUpper = 21.0,
      seriousShare = 0.5,
      growth4q = 0.0,
      score = score,
      firstFlaggedQuarter = Some(quarter),
      indicationFlag = false,
      spikeFlag = false,
      labeledStatus = status,
      decidingSetId = None,
      decidingVersion = None,
      passage = None,
      sectionsSearched = Seq.empty,
      triageStatus = Signal.Open
    )

  val Unlabeled: String = LabeledStatus.Unlabeled
  val Labeled: String = LabeledStatus.Labeled
  val NoLabel: String = LabeledStatus.NoLabel

  val History: Seq[SignalHistory] = Seq(
    // W1: two cases only in 2014Q3; dapagliflozin has no label yet in 2014Q4, canagliflozin is unlabeled
    row(Cana, "KETOACIDOSIS", "2014Q3", Unlabeled, a = 2L),
    row(Dapa, "KETOACIDOSIS", "2014Q3", NoLabel),
    row(Cana, "KETOACIDOSIS", "2014Q4", Unlabeled, score = 2.0),
    row(Empa, "KETOACIDOSIS", "2014Q4", Unlabeled, score = 3.5),
    row(Cana, "KETOACIDOSIS", "2015Q1", Unlabeled),
    row(Cana, "KETOACIDOSIS", "2016Q1", Labeled),
    // W2: flagged in the quarter of the warning
    row(Warfarin, "CALCIPHYLAXIS", "2017Q2", Unlabeled),
    row(Warfarin, "SKIN NECROSIS", "2017Q3", Unlabeled),
    // W3: a candidate, but on the label every time
    row(Metformin, "LACTIC ACIDOSIS", "2014Q3", Labeled),
    row(Metformin, "LACTIC ACIDOSIS", "2015Q3", Labeled),
    // not about any warning
    row(Metformin, "NAUSEA", "2014Q3", Unlabeled)
  )
}
