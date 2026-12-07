package medsignal.incremental.recalls

import scala.jdk.CollectionConverters._

import medsignal.clean.recalls.RecallClean
import medsignal.common.Settings
import medsignal.raw.recalls.RecallRaw
import org.apache.spark.sql.Dataset

/** What the weekly refresh fetches, and how. Pure where it can be. */
object RecallRefresh {

  private val ClosedKey = "medsignal.recalls.closedStatuses"
  private val BatchKey = "medsignal.recalls.fetchBatchSize"

  /** openFDA recall numbers look like `D-0572-2024`. Anything else is not put in a query. */
  private val NumberPattern = "[A-Za-z0-9][A-Za-z0-9-]*"

  /** `medsignal.recalls.closedStatuses`, lower-cased. */
  def closedStatuses: Set[String] = {
    val config = Settings.config
    val listed =
      if (config.hasPath(ClosedKey)) config.getStringList(ClosedKey).asScala.toSeq
      else Seq("Completed", "Terminated")
    listed.map(_.trim.toLowerCase).toSet
  }

  def batchSize: Int = math.max(1, Settings.int(BatchKey, 25))

  def isClosed(status: String, closed: Set[String]): Boolean =
    Option(status).exists(s => closed.contains(s.trim.toLowerCase))

  /** The recall numbers our table holds as open, sorted. */
  def openNumbers(current: Dataset[RecallClean], closed: Set[String]): Seq[String] = {
    import current.sparkSession.implicits._
    current
      .map(r => (r.recallNumber, r.status))
      .collect()
      .toSeq
      .collect { case (number, status) if !isClosed(status, closed) => number }
      .distinct
      .sorted
  }

  def isQueryable(number: String): Boolean = Option(number).exists(_.matches(NumberPattern))

  /** The openFDA search for several recall numbers: `recall_number:("A"+"B")`, which openFDA reads as A or B.
    * Numbers it does not hold are ignored. Checked on 2026-12-07; the form
    * `recall_number:"A"+recall_number:"B"` did not return both records and is not used.
    */
  def search(numbers: Seq[String]): String =
    numbers.map(n => s"%22$n%22").mkString("recall_number:(", "+", ")")

  /** The URL of one batch. `limit` is the batch size, so one page holds every record. */
  def url(enforcementUrl: String, numbers: Seq[String], apiKey: Option[String]): String = {
    val key = apiKey.map(k => s"&api_key=$k").getOrElse("")
    s"$enforcementUrl?search=${search(numbers)}&limit=${numbers.size}$key"
  }

  /** One row per recall number. Copies of one recall from one fetch are identical, so either is kept. */
  def dedupe(batch: Dataset[RecallRaw]): Dataset[RecallRaw] =
    batch.dropDuplicates("recall_number")

  /** Recalls whose status in `fetched` differs from `current`. */
  def statusChanges(current: Dataset[RecallClean], fetched: Dataset[RecallRaw]): Long =
    fetched
      .join(current.withColumnRenamed("recallNumber", "recall_number"), "recall_number")
      .filter(fetched("status") =!= current("status"))
      .count()
}
