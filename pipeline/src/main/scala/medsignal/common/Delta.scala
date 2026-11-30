package medsignal.common

import io.delta.tables.DeltaTable
import org.apache.spark.sql.{DataFrameWriter, Dataset, Encoder, SparkSession}

/** Read and write helpers for Delta tables addressed by path. */
object Delta {

  def read[T: Encoder](path: String)(implicit spark: SparkSession): Dataset[T] =
    spark.read.format("delta").load(path).as[T]

  /** True when `path` holds a Delta table. */
  def exists(path: String): Boolean = DeltaTable.isDeltaTable(SparkSession.active, path)

  def readOrEmpty[T: Encoder](path: String)(implicit spark: SparkSession): Dataset[T] =
    if (exists(path)) read[T](path) else spark.emptyDataset[T]

  /**
   * Replaces the table. With `partitionBy`, replaces only the partitions present in `ds`
   * (dynamic partition overwrite). The schema is never overwritten: a schema change fails.
   */
  def overwrite[T](ds: Dataset[T], path: String, partitionBy: Seq[String] = Nil): Unit = {
    val writer = ds.write.format("delta").mode("overwrite")
    if (partitionBy.isEmpty) writer.save(path)
    else partitioned(writer, partitionBy).option("partitionOverwriteMode", "dynamic").save(path)
  }

  def append[T](ds: Dataset[T], path: String, partitionBy: Seq[String] = Nil): Unit =
    partitioned(ds.write.format("delta").mode("append"), partitionBy).save(path)

  /**
   * Upsert by `keys`: a row whose keys match is replaced, any other row is inserted.
   * Creates the table when it does not exist. `ds` must be unique on `keys`; Delta fails otherwise.
   */
  def merge[T](ds: Dataset[T], path: String, keys: Seq[String]): Unit =
    if (!exists(path)) overwrite(ds, path)
    else {
      val condition = keys.map(k => s"target.`$k` = source.`$k`").mkString(" AND ")
      DeltaTable
        .forPath(ds.sparkSession, path)
        .as("target")
        .merge(ds.toDF().as("source"), condition)
        .whenMatched()
        .updateAll()
        .whenNotMatched()
        .insertAll()
        .execute()
    }

  private def partitioned[T](writer: DataFrameWriter[T], partitionBy: Seq[String]): DataFrameWriter[T] =
    if (partitionBy.isEmpty) writer else writer.partitionBy(partitionBy: _*)
}
