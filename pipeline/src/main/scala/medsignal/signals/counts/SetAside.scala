package medsignal.signals.counts

import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.functions.{broadcast, col, count, lit}

/** Cases of one formulary drug with one reaction that the counts leave out. Row of results `SetAside`, unique
  * on (`rxcui`, `term`). The count with them is the signal's `a` plus this.
  */
final case class SetAsidePair(rxcui: String, term: String, cases: Long)

/** How many cases the counts leave out in all, and why. Row of results `SetAsideTotal`. */
final case class SetAsideTotal(reason: String, cases: Long)

object SetAside {

  /** A report listing many drugs says little about any one of them. */
  val ManyDrugs: String = "many_drugs"

  /** The set-aside cases of each formulary drug and reaction. `aside` is one row per set-aside `caseid`. */
  def pairs(
      aside: Dataset[Long],
      drugs: Dataset[CaseDrug],
      reactions: Dataset[CaseReaction],
      formulary: Dataset[FormularyDrug]
  ): Dataset[SetAsidePair] = {
    import drugs.sparkSession.implicits._
    drugs
      .select(col("caseid"), col("rxcui"))
      .join(broadcast(formulary.select(col("rxcui")).distinct()), "rxcui")
      .join(broadcast(aside.toDF("caseid")), "caseid")
      .join(reactions.toDF(), "caseid")
      .groupBy(col("rxcui"), col("term"))
      .agg(count(lit(1)).as("cases"))
      .as[SetAsidePair]
  }
}
