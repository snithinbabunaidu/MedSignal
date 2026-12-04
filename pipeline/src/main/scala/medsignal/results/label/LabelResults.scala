package medsignal.results.label

import java.sql.Date

import medsignal.clean.labels.LabelVersion
import medsignal.common.{Cadence, Delta, RunContext, Stage, StageResult, Tables}
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.{Dataset, SparkSession}

/** One label version with its section texts. Row of `results.Label`, unique on (`setId`, `version`).
  *
  * @param sections
  *   LOINC code to section text
  */
final case class Label(
    setId: String,
    version: Int,
    rxcui: String,
    effectiveDate: Date,
    isReference: Boolean,
    sections: Map[String, String]
)

object LabelResults {

  def path: String = Tables.results("Label")

  /** Texts of one code joined with a blank line. `raw.label_section` keeps no position, so repeated codes are
    * joined in a fixed order (section title, then text) rather than in document order.
    */
  def sectionMap(sections: Seq[LabelSection]): Map[String, String] =
    sections
      .groupBy(_.loinc)
      .view
      .mapValues(_.sortBy(s => (s.sectionTitle.getOrElse(""), s.text)).map(_.text).mkString("\n\n"))
      .toMap

  /** One row per version of `versions`; a version with no section rows gets an empty map. */
  def build(versions: Dataset[LabelVersion], sections: Dataset[LabelSection])(implicit
      spark: SparkSession
  ): Dataset[Label] = {
    import spark.implicits._
    val bySection = sections
      .groupByKey(s => (s.setId, s.version))
      .mapGroups((key, rows) => (key._1, key._2, sectionMap(rows.toSeq)))
      .toDF("setId", "version", "sections")
    versions
      .join(bySection, Seq("setId", "version"), "left")
      .as[(String, Int, String, Date, Boolean, Boolean, Boolean, Option[Map[String, String]])]
      .map { case (setId, version, rxcui, date, _, _, isReference, map) =>
        Label(setId, version, rxcui, date, isReference, map.getOrElse(Map.empty))
      }
  }
}

/** Writes `results.Label` with a merge on (`setId`, `version`). */
final class LabelResultsStage extends Stage {

  val name: String = "results.label"

  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val versions = Delta.read[LabelVersion](Tables.clean("label_version"))
    val sections = Delta.read[LabelSection](Tables.raw("label_section"))
    Delta.merge(LabelResults.build(versions, sections), LabelResults.path, Seq("setId", "version"))
    StageResult(versions.count(), Delta.read[Label](LabelResults.path).count(), 0L)
  }
}
