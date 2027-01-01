package medsignal.raw.recalls

import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import java.security.MessageDigest
import java.time.{Instant, LocalDateTime, ZoneOffset}
import java.time.format.DateTimeFormatter

import medsignal.common.{
  Cadence,
  Checksum,
  Delta,
  Rejects,
  RunContext,
  RunManifest,
  Stage,
  StageResult,
  Tables
}
import org.apache.spark.sql.{Dataset, Row, SparkSession}
import org.apache.spark.sql.functions.{col, max}

/** Keeps the latest published copy of every recall in `raw.recall_raw`. */
final class RecallRawStage(http: () => Http, now: () => Instant) extends Stage {

  def this() = this(() => Http.fromSettings(), () => Instant.now())

  val name: String = "raw.recalls"

  val cadences: Set[Cadence] = Set(Cadence.Weekly, Cadence.Full)

  /** One entry of the run manifest: the files of a pull. */
  private final case class Pull(unit: String, paths: Seq[String], watermark: Option[String])

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val time = LocalDateTime.ofInstant(now(), ZoneOffset.UTC)
    val stamp = time.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    val today = time.format(DateTimeFormatter.BASIC_ISO_DATE)
    val client = OpenFdaClient.fromSettings(http(), stamp)
    // a table from before the code text was loaded is widened, and needs the bulk file again to fill it
    val widened = addCodeText(Tables.raw("recall_raw"))
    val known = RunManifest.watermark(RecallJsonReader.Source)

    val bulk =
      if (ctx.cadence == Cadence.Full || known.isEmpty || widened) {
        val paths = get(client.downloadBulk())
        Some(Pull(bulkUnit(paths), paths, newest(RecallJsonReader.read(paths, ctx).rows)))
      } else None
    val since = bulk.flatMap(_.watermark).orElse(known).getOrElse(today)
    val apiPaths = get(client.downloadSince(since, today))
    val api =
      if (apiPaths.isEmpty) None
      else
        Some(Pull(s"api-$stamp", apiPaths, newest(RecallJsonReader.read(apiPaths, ctx).rows)))

    val pulls = bulk.toSeq ++ api
    if (pulls.isEmpty) nothingNew
    else {
      val table = Tables.raw("recall_raw")
      val pull = RecallJsonReader.read(pulls.flatMap(_.paths), ctx)
      val rejected = pull.rejects.count()
      // rows that are already in the table as they are need no merge
      val changed = pull.rows.except(Delta.readOrEmpty[RecallRaw](table)).persist()
      val merged = changed.count()
      if (merged > 0L) Delta.merge(changed, table, Seq("recall_number"))
      changed.unpersist()
      if (rejected > 0L) Rejects.write(pull.rejects)
      if (merged == 0L && rejected == 0L) nothingNew
      else {
        pulls.foreach(p =>
          RunManifest.record(RecallJsonReader.Source, p.unit, checksum(p.paths), p.watermark)
        )
        StageResult(pull.read, merged, rejected, pulls.flatMap(_.watermark).sorted.lastOption)
      }
    }
  }

  /** Adds the `codeText` columns a stored table lacks. True when it added any. */
  private def addCodeText(table: String)(implicit spark: SparkSession): Boolean =
    Delta.exists(table) && {
      val held = spark.read.format("delta").load(table).columns.toSet
      val missing = RecallRaw.codeText.filterNot(held)
      if (missing.nonEmpty)
        spark.sql(s"ALTER TABLE delta.`$table` ADD COLUMNS (${missing.map(_ + " STRING").mkString(", ")})")
      missing.nonEmpty
    }

  private def nothingNew: StageResult = {
    println(s"$name: nothing new")
    StageResult(0L, 0L, 0L)
  }

  private def get[A](result: Either[String, A]): A =
    result.fold(message => throw new IllegalStateException(s"$name: $message"), identity)

  private def newest(rows: Dataset[RecallRaw]): Option[String] =
    rows.agg(max(col("report_date"))).collect().headOption.collect { case Row(d: String) => d }

  private def bulkUnit(paths: Seq[String])(implicit spark: SparkSession): String = {
    val updated = spark.read
      .schema("meta STRUCT<last_updated: STRING>")
      .option("multiLine", "true")
      .json(paths: _*)
      .agg(max(col("meta.last_updated")))
      .collect()
      .headOption
      .collect { case Row(d: String) => d }
    (paths.map(p => Paths.get(p).getFileName.toString) ++ updated).mkString(" ")
  }

  /** Of one file, its SHA-256; of several, the SHA-256 of theirs. */
  private def checksum(paths: Seq[String]): String = paths.map(Checksum.sha256) match {
    case Seq(one) => one
    case several  =>
      MessageDigest
        .getInstance("SHA-256")
        .digest(several.mkString("\n").getBytes(StandardCharsets.UTF_8))
        .map(b => f"${b & 0xff}%02x")
        .mkString
  }
}
