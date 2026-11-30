package medsignal.common

import java.sql.Timestamp

import org.apache.spark.sql.{Dataset, SparkSession}

/** One loaded unit of a source: a FAERS quarter, a label `setId:version`, a file. Row of `run_manifest`. */
final case class ManifestEntry(
    source: String,
    unit: String,
    checksum: String,
    watermark: Option[String],
    loadedAt: Timestamp
)

/** What has already been loaded, so that a run can skip it. Uses the active Spark session. */
object RunManifest {

  private def path: String = Tables.ops("run_manifest")

  /** The units already loaded for `source`. Empty when nothing was recorded yet. */
  def loaded(source: String): Set[String] = {
    val spark = SparkSession.active
    import spark.implicits._
    entries(source)(spark).map(_.unit).distinct().collect().toSet
  }

  def record(source: String, unit: String, checksum: String, watermark: Option[String]): Unit = {
    val spark = SparkSession.active
    import spark.implicits._
    val entry = ManifestEntry(source, unit, checksum, watermark, new Timestamp(System.currentTimeMillis()))
    Delta.append(Seq(entry).toDS(), path)
  }

  /**
   * The greatest non-empty watermark recorded for `source`, compared as text.
   * Callers must use sortable strings such as `2024Q3` or `yyyyMMdd`.
   */
  def watermark(source: String): Option[String] = {
    val spark = SparkSession.active
    import spark.implicits._
    entries(source)(spark).flatMap(_.watermark.filter(_.nonEmpty)).collect().sorted.lastOption
  }

  private def entries(source: String)(implicit spark: SparkSession): Dataset[ManifestEntry] = {
    import spark.implicits._
    Delta.readOrEmpty[ManifestEntry](path).filter($"source" === source)
  }
}
