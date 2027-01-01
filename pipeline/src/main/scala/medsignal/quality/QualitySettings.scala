package medsignal.quality

import scala.jdk.CollectionConverters._
import scala.util.Try

import cats.syntax.all._
import com.typesafe.config.{Config, ConfigUtil}

/** A table may shrink by `maxDropShare` or grow by `maxGrowthShare` of its previous row count. A table named
  * in `appendOnly` is a log that only gains rows: it may grow by any amount and may not lose a row.
  */
final case class RowCountLimits(
    maxDropShare: Double,
    maxGrowthShare: Double,
    appendOnly: Set[String] = Set.empty
)

/** The share of the rows a stage read that it may reject; `perStage` overrides `maxShare` for one stage. */
final case class RejectLimits(maxShare: Double, perStage: Map[String, Double]) {
  def allowed(stage: String): Double = perStage.getOrElse(stage, maxShare)
}

/** How far a score may fall below the last accepted one, and the floors used when there is none. */
final case class ExtractionLimits(tolerance: Double, minPrecision: Double, minRecall: Double)

/** When the AI second reader is warned about: the share of its quotes that are not in the label, the sections
  * without a usable answer, and how far a score may fall below that of the model and prompt before.
  */
final case class AiLimits(maxQuotesMissingShare: Double, maxFailedSections: Int, scoreTolerance: Double)

/** Everything `quality.checks` reads from configuration. Defaults are in `conf.d/C5.conf`. */
final case class QualitySettings(
    rowCount: RowCountLimits,
    rejects: RejectLimits,
    maxAgeDays: Map[String, Int],
    extraction: ExtractionLimits,
    tables: Seq[TableSpec],
    ai: AiLimits = AiLimits(0.02, 0, 0.0)
)

object QualitySettings {

  val Section: String = "medsignal.quality"

  /** Reads the section `medsignal.quality`. A `Left` names the key that is missing or has the wrong type. */
  def fromConfig(config: Config): Either[String, QualitySettings] =
    (for {
      quality <- attempt(config.getConfig(Section))
      rowCount <- attempt(
        RowCountLimits(
          quality.getDouble("rowCount.maxDropShare"),
          quality.getDouble("rowCount.maxGrowthShare"),
          if (quality.hasPath("rowCount.appendOnly"))
            quality.getStringList("rowCount.appendOnly").asScala.toSet
          else Set.empty[String]
        )
      )
      rejects <- attempt(
        RejectLimits(quality.getDouble("rejects.maxShare"), byStage(quality, "rejects.perStage"))
      )
      maxAgeDays <- attempt(byStage(quality, "freshness.maxAgeDays").map { case (stage, days) =>
        stage -> days.toInt
      })
      extraction <- attempt(
        ExtractionLimits(
          quality.getDouble("extraction.tolerance"),
          quality.getDouble("extraction.minPrecision"),
          quality.getDouble("extraction.minRecall")
        )
      )
      ai <- attempt(
        AiLimits(
          quality.getDouble("ai.maxQuotesMissingShare"),
          quality.getInt("ai.maxFailedSections"),
          quality.getDouble("ai.scoreTolerance")
        )
      )
      tables <- TableSpec.fromConfig(quality)
    } yield QualitySettings(rowCount, rejects, maxAgeDays, extraction, tables, ai))
      .leftMap(problem => s"$Section: $problem")

  /** A map from stage name to number. A stage name contains a dot, so it is one quoted key in the file
    * (`"raw.faers" = 200`) and a nested path when it comes from a system property; both read the same here.
    */
  private def byStage(quality: Config, path: String): Map[String, Double] =
    if (!quality.hasPath(path)) Map.empty
    else {
      val section = quality.getConfig(path)
      section
        .entrySet()
        .asScala
        .map(_.getKey)
        .map(key => ConfigUtil.splitPath(key).asScala.mkString(".") -> section.getDouble(key))
        .toMap
    }

  private def attempt[A](read: => A): Either[String, A] =
    Try(read).toEither.leftMap(e => Option(e.getMessage).getOrElse(e.getClass.getName))
}
