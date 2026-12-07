package medsignal.incremental.recalls

import java.nio.file.{Files, Path, Paths}
import java.time.{Instant, LocalDateTime, ZoneOffset}
import java.time.format.DateTimeFormatter

import medsignal.clean.recalls.{RecallClean, RecallStage}
import medsignal.common.{
  Cadence,
  Delta,
  Rejects,
  RunContext,
  RunManifest,
  Settings,
  Stage,
  StageResult,
  Tables
}
import medsignal.raw.recalls.{Http, RecallJsonReader, RecallRaw}
import org.apache.spark.sql.{Row, SparkSession}
import org.apache.spark.sql.functions.{col, max}
import org.slf4j.LoggerFactory

/** Re-fetches, by number, every recall that `clean.recall` holds as open, and merges the answers into
  * `raw.recall_raw`. `raw.recalls` (I7) fetches recalls by report date and those openFDA lists as `Ongoing`
  * now; a recall that has just closed without a new report date is in neither list, and this stage is what
  * catches it. `clean.recall` runs after this stage and rebuilds from raw.
  */
final class RecallIncrementalStage(http: () => Http, now: () => Instant) extends Stage {

  def this() = this(() => Http.fromSettings(), () => Instant.now())

  val name: String = "incremental.recalls"

  val cadences: Set[Cadence] = Set(Cadence.Weekly)

  private val log = LoggerFactory.getLogger(getClass)
  private val notFound = "NOT_FOUND"

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val cleanPath = RecallStage.path
    if (!Delta.exists(cleanPath) || RunManifest.watermark(RecallJsonReader.Source).isEmpty) {
      println(s"$name: no recalls loaded yet; run `run full` first")
      StageResult(0L, 0L, 0L)
    } else {
      val current = Delta.read[RecallClean](cleanPath)
      val open = RecallRefresh.openNumbers(current, RecallRefresh.closedStatuses)
      val (queryable, odd) = open.partition(RecallRefresh.isQueryable)
      if (odd.nonEmpty) log.warn(s"$name: ${odd.size} recall numbers not fit for a query: ${odd.take(5)}")
      val paths = fetch(queryable)
      if (paths.isEmpty) {
        println(s"$name: no open recalls to refresh")
        StageResult(0L, 0L, 0L)
      } else {
        val pull = RecallJsonReader.read(paths, ctx)
        val fetched = RecallRefresh.dedupe(pull.rows).persist()
        val table = Tables.raw("recall_raw")
        // only rows that differ from raw are merged, as raw.recalls does
        val changed = fetched.except(Delta.readOrEmpty[RecallRaw](table)).persist()
        val merged = changed.count()
        val statusChanged = RecallRefresh.statusChanges(current, fetched)
        if (merged > 0L) Delta.merge(changed, table, Seq("recall_number"))
        val rejected = pull.rejects.count()
        if (rejected > 0L) Rejects.write(pull.rejects)
        val newest =
          fetched.agg(max(col("report_date"))).collect().headOption.collect { case Row(d: String) =>
            d
          }
        RunManifest.record(name, ctx.runId, "", newest)
        println(
          s"$name: ${queryable.size} open recalls asked for, ${fetched.count()} returned, $merged changed, " +
            s"$statusChanged with a new status"
        )
        changed.unpersist()
        fetched.unpersist()
        StageResult(pull.read, merged, rejected, newest)
      }
    }
  }

  /** One file per batch under `raw/recalls/refresh-<time>/`. A batch none of whose numbers openFDA holds
    * gives no file.
    */
  private def fetch(numbers: Seq[String]): Seq[String] =
    if (numbers.isEmpty) Seq.empty
    else {
      val stamp =
        LocalDateTime.ofInstant(now(), ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
      val dir = Paths.get(Settings.rawDir("recalls")).resolve(s"refresh-$stamp")
      val config = Settings.config
      val enforcementUrl = config.getString("medsignal.openfda.enforcementUrl")
      val keyPath = "medsignal.openfda.apiKey"
      val apiKey = if (config.hasPath(keyPath)) Some(config.getString(keyPath)).filter(_.nonEmpty) else None
      val client = http()
      numbers
        .grouped(RecallRefresh.batchSize)
        .zipWithIndex
        .flatMap { case (batch, i) =>
          client.get(RecallRefresh.url(enforcementUrl, batch, apiKey)) match {
            case Right(body) => Some(save(dir.resolve(f"batch-$i%04d.json"), body))
            case Left(message) if message.contains(notFound) => None
            case Left(message) => throw new IllegalStateException(s"$name: $message")
          }
        }
        .toSeq
    }

  private def save(path: Path, body: Array[Byte]): String = {
    Files.createDirectories(path.getParent)
    Files.write(path, body)
    path.toString
  }
}
