package medsignal.raw.trials

import java.nio.charset.StandardCharsets
import java.nio.file.{Path, Paths}
import java.security.MessageDigest
import java.time.{Instant, LocalDate, ZoneOffset}
import java.time.format.DateTimeFormatter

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
import medsignal.raw.recalls.Http
import org.apache.spark.sql.SparkSession

/** Replaces `raw.trial_adverse_event` with the posted results of the formulary drugs' trials. */
final class TrialsRawStage(http: () => Http, now: () => Instant) extends Stage {

  def this() = this(() => Http.fromSettings(), () => Instant.now())

  val name: String = "raw.trials"

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    val formulary = FormularyNames.read()
    if (formulary.isEmpty)
      throw new IllegalStateException("raw.formulary is empty; run raw.formulary first")

    val dir = Paths.get(Settings.rawDir("trials"))
    val client = new TrialsClient(
      http(),
      Settings.config.getString("medsignal.trials.baseUrl"),
      Settings.int("medsignal.trials.pageSize", 100)
    )
    val pages = downloadAll(client, formulary, dir, again = ctx.cadence == Cadence.Full)
    val load = TrialJsonReader.read(dir.toString, formulary, ctx)
    println(s"$name: ${formulary.size} ingredients, $pages pages, ${load.counts}")

    Delta.overwrite(load.rows, Tables.raw("trial_adverse_event"))
    Rejects.write(load.rejects)
    val date = LocalDate.ofInstant(now(), ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE)
    RunManifest.record(TrialJsonReader.Source, date, checksum(formulary.map(_._1)), Some(date))
    StageResult(load.counts.rowsIn, load.counts.rowsOut, load.counts.rowsRejected)
  }

  private def downloadAll(
      client: TrialsClient,
      formulary: Seq[(String, String)],
      dir: Path,
      again: Boolean
  ): Int =
    formulary
      .foldLeft[Either[String, Int]](Right(0)) { case (total, (rxcui, ingredient)) =>
        total.flatMap(n => client.download(rxcui, ingredient, dir, again).map(n + _))
      }
      .fold(message => throw new IllegalStateException(s"$name: $message"), identity)

  private def checksum(rxcuis: Seq[String]): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(rxcuis.sorted.mkString(",").getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString
}
