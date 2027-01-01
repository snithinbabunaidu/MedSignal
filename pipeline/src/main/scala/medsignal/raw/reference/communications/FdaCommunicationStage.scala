package medsignal.raw.reference.communications

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.sql.Date
import java.time.{LocalDate, ZoneOffset}

import medsignal.common.{Cadence, Delta, Reject, Rejects, RunContext, Settings, Stage, StageResult, Tables}
import medsignal.raw.recalls.Http
import org.apache.spark.sql.SparkSession
import org.slf4j.LoggerFactory

/** Reads FDA's index of Drug Safety Communications (one request a run) into `raw.fda_safety_communication`,
  * keeping what was there before.
  *
  * The source is a web page, so it can be down or change its layout. That must not stop the rest of a run:
  * the stage then records one reject with the reason, leaves the table as it was and returns.
  */
final class FdaCommunicationStage(http: () => Http, today: () => LocalDate) extends Stage {

  def this() = this(() => Http.fromSettings(), () => LocalDate.now(ZoneOffset.UTC))

  private val log = LoggerFactory.getLogger(classOf[FdaCommunicationStage])

  val name: String = "raw.fda_safety_communication"

  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Weekly, Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val url = Settings.config.getString("medsignal.fda.communicationsUrl")
    val day = today()
    val path = Tables.raw("fda_safety_communication")

    def reject(raw: String, reason: String) =
      Reject("fda_safety_communication", url, 0L, raw, reason, ctx.runId)

    val page = http().get(url).flatMap { body =>
      // the page as served is kept, to see what a later change of layout did
      val kept = Paths.get(Settings.rawDir("fda_communications")).resolve(s"index-$day.html")
      Files.createDirectories(kept.getParent)
      Files.write(kept, body)
      CommunicationPage.read(new String(body, StandardCharsets.UTF_8), url)
    }

    page match {
      case Left(reason) =>
        log.warn(s"$name: nothing read, the table is left as it was: $reason")
        Rejects.write(Seq(reject("", reason)).toDS())
        StageResult(0L, 0L, 1L)

      case Right(read) =>
        val known = Delta.readOrEmpty[FdaCommunication](path).collect().map(c => c.url -> c).toMap
        val seen = Date.valueOf(day)
        val now = read.listed.map { l =>
          l.url -> FdaCommunication(
            l.url,
            l.title,
            l.published,
            known.get(l.url).fold(seen)(_.firstSeen),
            seen
          )
        }.toMap
        val all = (known ++ now).values.toSeq.sortBy(c => (c.published.getTime, c.url))
        Delta.overwrite(all.toDS().coalesce(1), path)
        if (read.unread.nonEmpty) Rejects.write(read.unread.map((reject _).tupled).toDS())
        StageResult(
          rowsIn = (read.listed.size + read.unread.size).toLong,
          rowsOut = all.size.toLong,
          rowsRejected = read.unread.size.toLong,
          newestSourceDate = Some(all.map(_.published.toString).max)
        )
    }
  }
}
