package medsignal.changes

import medsignal.common.{Delta, Tables}
import org.apache.spark.sql.{Dataset, Encoder, SparkSession}

/** The state this stage saw at the end of its previous run. */
trait PreviousState {

  /** The stored state of `table`, or `None` before the first `remember`. */
  def before[T: Encoder](table: String)(implicit spark: SparkSession): Option[Dataset[T]]

  /** Stores `now` as the state of `table` for the next run. */
  def remember[T](table: String, now: Dataset[T]): Unit
}

/** Snapshots in `ops.changes_snapshot_<table>`, overwritten with the compared columns at the end of each run.
  *
  * Chosen over Delta time travel because `results.Signal` and `clean.label_version` are overwritten on every
  * run and are written several times per run, and a `VACUUM` would remove the version a time-travel read
  * needs. A snapshot holds exactly the state the previous run compared, whatever happened in between.
  */
object SnapshotState extends PreviousState {

  def path(table: String): String = Tables.ops(s"changes_snapshot_$table")

  def before[T: Encoder](table: String)(implicit spark: SparkSession): Option[Dataset[T]] =
    if (Delta.exists(path(table))) Some(Delta.read[T](path(table))) else None

  /** `now` is cached and counted first: it may be read from the very table being replaced. */
  def remember[T](table: String, now: Dataset[T]): Unit = {
    val materialized = now.localCheckpoint(eager = true)
    Delta.overwrite(materialized, path(table))
  }
}
