package medsignal.clean.casedetail

import medsignal.common.Settings
import org.apache.spark.sql.SparkSession

/** Session settings for the joins of the case detail stages, which move 40 to 80 million rows each.
  *
  * With the pipeline's default number of shuffle partitions a task has to sort several hundred megabytes,
  * more than its share of the heap, and Spark then spills in tiny pieces and can run out of memory when it
  * merges them. Spark's adaptive execution would also merge small partitions back into large ones. So these
  * stages run with more partitions and with that merging switched off; each task's sort then fits in memory.
  */
object LargeJoins {

  private val PartitionsKey = "spark.sql.shuffle.partitions"
  private val CoalesceKey = "spark.sql.adaptive.coalescePartitions.enabled"

  /** `medsignal.casedetail.shufflePartitions`, default 128. */
  def partitions: Int = Settings.int("medsignal.casedetail.shufflePartitions", 128)

  /** Runs `body` with the settings above and then puts the session's own settings back. */
  def apply[A](spark: SparkSession)(body: => A): A = {
    val before = Seq(PartitionsKey, CoalesceKey).map(k => k -> spark.conf.getOption(k))
    spark.conf.set(PartitionsKey, partitions.toString)
    spark.conf.set(CoalesceKey, "false")
    try body
    finally
      before.foreach {
        case (k, Some(value)) => spark.conf.set(k, value)
        case (k, None)        => spark.conf.unset(k)
      }
  }
}
