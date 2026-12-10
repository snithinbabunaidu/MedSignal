package medsignal.backtest.asof

import java.sql.Date

import medsignal.clean.cases.Case
import medsignal.clean.labels.LabelVersion
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.functions.col

/** What existed at the end of a quarter: nothing dated later may reach a row built from these. */
object AsOfInputs {

  /** The cases first received by the end of `q`. `Case.quarter` is the quarter of first receipt, and a case
    * that is followed up later keeps it, so the case is included with the content of its latest version.
    */
  def cases(all: Dataset[Case], q: String): Dataset[Case] = all.filter(col("quarter") <= q)

  /** The rows of a table that has a `quarter` column, up to `q`. For the count tables this is the count as of
    * `q`: a case is counted in one quarter only, so counts add up across quarters.
    */
  def upTo[T](rows: Dataset[T], q: String): Dataset[T] = rows.filter(col("quarter") <= q)

  private def day(d: Date): Long = d.toLocalDate.toEpochDay

  /** The label versions in effect by `end`, with `isReference` set on one row per ingredient at most: the
    * reference label as of that day.
    *
    *   1. When versions of today's reference label exist by then, the one current on that day: the latest
    *      effective date, then the highest version.
    *   1. Otherwise the single-ingredient version with the latest effective date; a brand label first on a
    *      tie, then the lowest `setId`.
    *   1. Otherwise the ingredient has no reference label on that day.
    */
  def labelVersionsAt(all: Seq[LabelVersion], end: Date): Seq[LabelVersion] = {
    val known = all.filter(v => !v.effectiveDate.after(end))
    val chosen = known
      .groupBy(_.rxcui)
      .values
      .flatMap { versions =>
        val reference = versions.filter(_.isReference)
        val single = versions.filter(_.isSingleIngredient)
        if (reference.nonEmpty)
          Some(reference.minBy(v => (-day(v.effectiveDate), -v.version, v.setId)))
        else if (single.nonEmpty)
          Some(single.minBy(v => (-day(v.effectiveDate), !v.isBrand, v.setId, -v.version)))
        else None
      }
      .map(v => (v.setId, v.version))
      .toSet
    known.map(v => v.copy(isReference = chosen((v.setId, v.version))))
  }

  /** `labelVersionsAt` the last day of `q`. Nothing when `q` is not a quarter. */
  def labelVersions(all: Seq[LabelVersion], q: String): Seq[LabelVersion] =
    Quarters.endDate(q).map(labelVersionsAt(all, _)).getOrElse(Seq.empty)
}
