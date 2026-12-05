package medsignal.clean.labels

import java.sql.Date

import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{broadcast, col, lit}

/** A label `setId` as the reference rule sees it: the facts of its latest version.
  *
  * @param isSingleIngredient
  *   of the latest version; only such sets are candidates
  */
final case class SetSummary(
    setId: String,
    rxcui: String,
    isBrand: Boolean,
    isSingleIngredient: Boolean,
    latestVersion: Int,
    latestEffectiveDate: Date
)

/** The chosen reference `setId` of an ingredient. */
final case class ReferenceChoice(rxcui: String, setId: String)

/** The reference label of an ingredient: the brand-name label where one exists, otherwise the most recent
  * single-ingredient label. Ties go to the lowest `setId`, only to make the result repeatable.
  */
object ReferenceLabel {

  def choose(candidates: Seq[SetSummary]): Option[String] = {
    val single = candidates.filter(_.isSingleIngredient)
    val brands = single.filter(_.isBrand)
    val group = if (brands.nonEmpty) brands else single
    group
      .sortBy(s => (-s.latestEffectiveDate.toLocalDate.toEpochDay, s.setId))
      .headOption
      .map(_.setId)
  }

  /** The latest version of each `setId`, as a summary. */
  def summaries(versions: Dataset[LabelVersion])(implicit spark: SparkSession): Dataset[SetSummary] = {
    import spark.implicits._
    versions
      .groupByKey(_.setId)
      .mapGroups { (setId, rows) =>
        val latest = rows.maxBy(_.version)
        SetSummary(
          setId,
          latest.rxcui,
          latest.isBrand,
          latest.isSingleIngredient,
          latest.version,
          latest.effectiveDate
        )
      }
  }

  /** The reference `setId` per `rxcui`. */
  def choices(versions: Dataset[LabelVersion])(implicit spark: SparkSession): Dataset[ReferenceChoice] = {
    import spark.implicits._
    summaries(versions)
      .groupByKey(_.rxcui)
      .flatMapGroups((rxcui, sets) => choose(sets.toSeq).map(ReferenceChoice(rxcui, _)).toSeq)
  }

  /** `isReference` set on every single-ingredient version of each chosen `setId`, cleared elsewhere. */
  def mark(versions: Dataset[LabelVersion])(implicit spark: SparkSession): Dataset[LabelVersion] = {
    import spark.implicits._
    val chosen = choices(versions).select(col("setId"), lit(true).as("_chosen"))
    versions
      .join(broadcast(chosen), Seq("setId"), "left")
      .withColumn("isReference", col("_chosen").isNotNull && col("isSingleIngredient"))
      .select(LabelVersions.Columns.map(col): _*)
      .as[LabelVersion]
  }
}
