package medsignal.common

import org.apache.spark.sql.SparkSession

/** The Spark session for real runs. Tests use `SparkTestSession` instead. */
object SparkSessions {

  /** Master and shuffle partitions come from `Settings`; Delta is configured; the session time zone is UTC.
    */
  def create(appName: String): SparkSession =
    SparkSession
      .builder()
      .appName(appName)
      .master(Settings.string("medsignal.spark.master", "local[*]"))
      .config("spark.sql.shuffle.partitions", Settings.int("medsignal.spark.shufflePartitions", 16).toString)
      .config("spark.sql.extensions", "io.delta.sql.DeltaSparkSessionExtension")
      .config("spark.sql.catalog.spark_catalog", "org.apache.spark.sql.delta.catalog.DeltaCatalog")
      .config("spark.sql.session.timeZone", "UTC")
      .getOrCreate()
}
