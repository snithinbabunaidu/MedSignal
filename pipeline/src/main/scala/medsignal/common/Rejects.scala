package medsignal.common

import org.apache.spark.sql.Dataset

/** The only writer of the rejects table. Stages call this; they do not append to the table themselves. */
object Rejects {

  /** Appends to `Tables.ops("rejects")`. An empty dataset is fine. */
  def write(rejects: Dataset[Reject]): Unit = Delta.append(rejects, Tables.ops("rejects"))
}
