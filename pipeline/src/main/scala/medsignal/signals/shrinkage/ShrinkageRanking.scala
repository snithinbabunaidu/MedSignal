package medsignal.signals.shrinkage

import java.util.Locale

import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.signal.{PairTable, Signal}
import medsignal.stats.{Disproportionality, TwoByTwo}
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.functions.col

/** A pair with the value it is ranked by, before it has a rank. */
final case class Valued(rxcui: String, term: String, a: Long, value: Double)

/** The three rankings that are compared. Each list is ordered by its value, highest first; ties go to the
  * pair with more cases, then by `rxcui`, then by `term`, so the lists are repeatable.
  */
object ShrinkageRanking {

  /** The fewest cases a pair needs to be ranked by IC025. Below three the closed form of IC025 is not a lower
    * bound (`docs/results/G2.md`).
    */
  val MinCases: Long = 3L

  /** The signals by `score`. */
  def byScore(signals: Dataset[Signal], k: Int): Seq[Ranked] = {
    import signals.sparkSession.implicits._
    ranked(signals.map(s => Valued(s.rxcui, s.term, s.a, s.score)), k)
  }

  /** The signals by the lower end of the odds-ratio interval. */
  def byRorLower(signals: Dataset[Signal], k: Int): Seq[Ranked] = {
    import signals.sparkSession.implicits._
    ranked(signals.map(s => Valued(s.rxcui, s.term, s.a, s.rorLower)), k)
  }

  /** Every formulary pair with at least three cases and an IC025 above zero, screened or not, by IC025. */
  def byIc025(pairs: Dataset[PairTable], k: Int): Seq[Ranked] = {
    import pairs.sparkSession.implicits._
    ranked(
      pairs
        .filter(_.a >= MinCases)
        .map(p => Valued(p.rxcui, p.term, p.a, Disproportionality.ic025(TwoByTwo(p.a, p.b, p.c, p.d))))
        .filter(_.value > 0.0),
      k
    )
  }

  private def ranked(valued: Dataset[Valued], k: Int): Seq[Ranked] =
    valued
      .orderBy(col("value").desc, col("a").desc, col("rxcui"), col("term"))
      .limit(k)
      .collect()
      .toSeq
      .zipWithIndex
      .map { case (v, i) => Ranked(v.rxcui, v.term, v.a, v.value, i + 1) }

  /** The known warnings as (`rxcui`, `term`) pairs, from the rows of `raw.fda_warning` (columns `scope`,
    * `target`, `terms`). A `drug` warning names the drug; a `class` warning is expanded to every formulary
    * drug of that class. Terms are upper-cased and trimmed.
    */
  def warningPairs(warnings: DataFrame, formulary: Dataset[FormularyDrug]): Set[(String, String)] = {
    import formulary.sparkSession.implicits._
    val byClass = formulary.collect().groupBy(_.drugClass).map { case (drugClass, drugs) =>
      drugClass -> drugs.map(_.rxcui).toSeq
    }
    warnings
      .select(col("scope"), col("target"), col("terms"))
      .as[(String, String, Seq[String])]
      .collect()
      .toSeq
      .flatMap { case (scope, target, terms) =>
        val drugs = if (scope == "class") byClass.getOrElse(target, Seq.empty) else Seq(target)
        for (drug <- drugs; term <- terms) yield (drug, term.trim.toUpperCase(Locale.ROOT))
      }
      .toSet
  }
}
