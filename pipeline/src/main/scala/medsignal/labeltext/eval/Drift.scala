package medsignal.labeltext.eval

import medsignal.labeltext.labeled.LabeledReaction
import org.apache.spark.sql.{Column, DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{col, lead, lit, when}

/** A term whose status changed between two label versions, or between two extractor versions.
  *
  * @param kind
  *   `label_version` or `extractor_version`
  * @param fromStatus
  *   `absent`, `labeled` or `negated`
  */
final case class ExtractionDrift(
    kind: String,
    setId: String,
    fromVersion: Int,
    toVersion: Int,
    fromExtractorVersion: String,
    toExtractorVersion: String,
    term: String,
    fromStatus: String,
    toStatus: String,
    runId: String
)

/** The two comparisons over `results.LabeledReaction`. */
object Drift {

  val LabelVersionKind: String = "label_version"
  val ExtractorVersionKind: String = "extractor_version"

  val Absent: String = "absent"
  val Labeled: String = "labeled"
  val Negated: String = "negated"

  private def statusOf(negated: Column): Column =
    when(negated.isNull, lit(Absent)).when(negated, lit(Negated)).otherwise(lit(Labeled))

  /** For the extractor version `current`: each version of a `setId` against the next higher version present.
    */
  def labelVersions(rows: Dataset[LabeledReaction], current: String, runId: String)(implicit
      spark: SparkSession
  ): Dataset[ExtractionDrift] = {
    import spark.implicits._
    val mine = rows.filter(col("extractorVersion") === current)
    val pairs = mine
      .select("setId", "version")
      .distinct()
      .withColumn("toVersion", lead(col("version"), 1).over(Window.partitionBy("setId").orderBy("version")))
      .filter(col("toVersion").isNotNull)
      .withColumnRenamed("version", "fromVersion")
    val from = mine.select(
      col("setId"),
      col("version").as("fromVersion"),
      col("term"),
      col("negated").as("fromNegated")
    )
    val to =
      mine.select(col("setId"), col("version").as("toVersion"), col("term"), col("negated").as("toNegated"))
    val left = pairs.join(from, Seq("setId", "fromVersion"))
    val right = pairs.join(to, Seq("setId", "toVersion"))
    compare(left, right, Seq("setId", "fromVersion", "toVersion", "term"))
      .select(
        lit(LabelVersionKind).as("kind"),
        col("setId"),
        col("fromVersion"),
        col("toVersion"),
        lit(current).as("fromExtractorVersion"),
        lit(current).as("toExtractorVersion"),
        col("term"),
        col("fromStatus"),
        col("toStatus"),
        lit(runId).as("runId")
      )
      .as[ExtractionDrift]
  }

  /** `previous` against `current` on every (`setId`, `version`) that has rows under both. */
  def extractorVersions(rows: Dataset[LabeledReaction], previous: String, current: String, runId: String)(
      implicit spark: SparkSession
  ): Dataset[ExtractionDrift] = {
    import spark.implicits._
    def under(v: String) = rows.filter(col("extractorVersion") === v)
    val both = under(previous)
      .select("setId", "version")
      .distinct()
      .intersect(under(current).select("setId", "version").distinct())
    val left = under(previous)
      .join(both, Seq("setId", "version"))
      .select(col("setId"), col("version"), col("term"), col("negated").as("fromNegated"))
    val right = under(current)
      .join(both, Seq("setId", "version"))
      .select(col("setId"), col("version"), col("term"), col("negated").as("toNegated"))
    compare(left, right, Seq("setId", "version", "term"))
      .select(
        lit(ExtractorVersionKind).as("kind"),
        col("setId"),
        col("version").as("fromVersion"),
        col("version").as("toVersion"),
        lit(previous).as("fromExtractorVersion"),
        lit(current).as("toExtractorVersion"),
        col("term"),
        col("fromStatus"),
        col("toStatus"),
        lit(runId).as("runId")
      )
      .as[ExtractionDrift]
  }

  /** Full outer join on `keys`; rows whose status differs. */
  private def compare(left: DataFrame, right: DataFrame, keys: Seq[String]): DataFrame =
    left
      .join(right, keys, "full_outer")
      .withColumn("fromStatus", statusOf(col("fromNegated")))
      .withColumn("toStatus", statusOf(col("toNegated")))
      .filter(col("fromStatus") =!= col("toStatus"))
}
