package medsignal.backtest.scoring

import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.warnings.FdaWarning
import org.apache.spark.sql.Dataset

/** Resolves a warning to the drug and reaction pairs it is about: every target drug with every term. */
object WarningMatcher {

  /** Text is compared trimmed and in upper case, which is also how FAERS terms are stored. */
  def normal(text: String): String = text.trim.toUpperCase

  /** The formulary drugs a warning is about: for scope `drug` the drug with that `rxcui`, for scope `class`
    * every drug of that class. A drug target is never compared with a class name, nor the reverse.
    */
  def drugs(warning: FdaWarning, formulary: Seq[FormularyDrug]): Seq[String] = {
    val target = normal(warning.target)
    val matched = normal(warning.scope) match {
      case scope if scope == normal(FdaWarning.Drug)  => formulary.filter(f => normal(f.rxcui) == target)
      case scope if scope == normal(FdaWarning.Class) => formulary.filter(f => normal(f.drugClass) == target)
      case _                                          => Seq.empty
    }
    matched.map(_.rxcui).distinct
  }

  /** One pair per target drug and term. A warning whose target is not on the formulary gives none. */
  def pairsOf(warnings: Seq[FdaWarning], formulary: Seq[FormularyDrug]): Seq[WarningPair] =
    for {
      warning <- warnings
      rxcui <- drugs(warning, formulary)
      term <- warning.terms.map(normal).filter(_.nonEmpty).distinct
    } yield WarningPair(warning.warningId, rxcui, term)

  /** Both tables are a few dozen rows, so the match is made on the driver. */
  def pairs(warnings: Dataset[FdaWarning], formulary: Dataset[FormularyDrug]): Dataset[WarningPair] = {
    import warnings.sparkSession.implicits._
    pairsOf(warnings.collect().toSeq, formulary.collect().toSeq).toDS()
  }
}
