package medsignal.advanced.classeffect

import medsignal.backtest.asof.Quarters
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.warnings.FdaWarning
import org.apache.spark.sql.Dataset

/** Compares the class-scope FDA warnings with the quarters in which the class rule first held.
  *
  * It reads the first-flagged quarters built from the history, not today's `results.ClassSignal`: a class
  * signal that is on the label today is absent from that table but may well have been flagged in the past.
  */
object ClassWarningCheck {

  private def normal(text: String): String = text.trim.toUpperCase

  private def isClassScope(w: FdaWarning): Boolean = normal(w.scope) == normal(FdaWarning.Class)

  /** One result per class-scope warning and term. Drug-scope warnings give none. The target is matched to a
    * formulary class, and a term to a class term, trimmed and in upper case.
    *
    * @param firstFlagged
    *   (class, term, quarter) rows of `ClassEffects.firstFlagged`
    */
  def checkAll(
      firstFlagged: Seq[(String, String, String)],
      warnings: Seq[FdaWarning],
      formulary: Seq[FormularyDrug]
  ): Seq[ClassWarningResult] = {
    val first = firstFlagged.map { case (drugClass, term, quarter) =>
      (normal(drugClass), normal(term)) -> quarter
    }.toMap
    val spelled = formulary.map(f => normal(f.drugClass) -> f.drugClass).toMap
    for {
      w <- warnings.filter(isClassScope)
      term <- w.terms.map(normal).filter(_.nonEmpty).distinct
    } yield {
      val warningQuarter = Quarters.of(w.warningDate)
      val flagged = first.get((normal(w.target), term))
      val lead = for {
        quarter <- flagged
        at <- Quarters.index(quarter)
        warned <- Quarters.index(warningQuarter)
      } yield warned - at
      ClassWarningResult(
        w.warningId,
        spelled.getOrElse(normal(w.target), w.target),
        term,
        warningQuarter,
        flagged,
        lead,
        flaggedBefore = lead.exists(_ >= 1)
      )
    }
  }

  /** The tables are a few dozen rows and the first-flagged quarters a few thousand, so the check is made on
    * the driver.
    */
  def check(
      firstFlagged: Dataset[(String, String, String)],
      warnings: Dataset[FdaWarning],
      formulary: Dataset[FormularyDrug]
  ): Seq[ClassWarningResult] =
    checkAll(firstFlagged.collect().toSeq, warnings.collect().toSeq, formulary.collect().toSeq)

  /** One result per warning: the term that was flagged first, or its first term when none ever was. A warning
    * is flagged before the FDA when any of its terms is, and the earliest flag is such a term if one exists.
    */
  def perWarning(results: Seq[ClassWarningResult]): Seq[ClassWarningResult] =
    results
      .groupBy(_.warningId)
      .values
      .flatMap(
        _.sortBy(r => (r.firstFlaggedQuarter.isEmpty, r.firstFlaggedQuarter.getOrElse(""), r.term)).headOption
      )
      .toSeq
      .sortBy(r => (r.warningQuarter, r.warningId))

  /** Class-scope warnings flagged at least one quarter before the FDA. */
  def flaggedBefore(results: Seq[ClassWarningResult]): Int = perWarning(results).count(_.flaggedBefore)
}
