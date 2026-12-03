package medsignal.raw.rxnorm

import java.nio.file.Paths
import java.time.{LocalDate, ZoneOffset}
import java.time.format.DateTimeFormatter

import cats.syntax.all._
import medsignal.common.{Cadence, RunContext, RunManifest, Settings, Stage, StageResult}
import org.slf4j.LoggerFactory

/** Loads RxNorm and RxClass into `raw.rxnorm_names`, `raw.rxnorm_ingredient_map` and `raw.rxclass`.
  *
  * The three parts run in order and the stage returns the sum of their counts. The two RxNorm tables are
  * replaced only when the downloaded release is new (always under the `Full` cadence); `raw.rxclass` is
  * rebuilt on every run from the responses on disk.
  *
  * @param http
  *   where the zip and the RxClass responses come from; tests pass a fake
  * @param sleep
  *   how to wait between requests
  * @param today
  *   the watermark written to the run manifest, `yyyyMMdd`
  */
final class RxNormRawStage(http: HttpSource, sleep: Long => Unit, today: () => String) extends Stage {

  def this() = this(
    new JdkHttpSource(Settings.int("medsignal.http.timeoutSeconds", 120)),
    millis => Thread.sleep(millis),
    () => RxNormRawStage.utcToday()
  )

  val name: String = "raw.rxnorm"

  /** There is no monthly cadence. */
  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  private val log = LoggerFactory.getLogger("medsignal.raw.rxnorm.RxNormRawStage")

  def run(ctx: RunContext): StageResult = {
    val config = Settings.config
    val policy = HttpPolicy(
      attempts = config.getInt("medsignal.http.retries") + 1,
      pauseMillis = 2000L,
      gapMillis = 1000L / math.max(1, config.getInt("medsignal.http.requestsPerSecond")),
      sleep = sleep
    )

    val download = new RxNormDownload(
      http,
      config.getString("medsignal.rxnorm.prescribeUrl"),
      Paths.get(Settings.rawDir(RxNormNamesLoader.Source)),
      policy
    )
    val relaSource = config.getString("medsignal.rxnorm.relaSource")
    val client = new RxClassClient(
      http,
      config.getString("medsignal.rxnorm.rxclassBaseUrl"),
      relaSource,
      Paths.get(Settings.rawDir(RxNormRawStage.ResponsesFolder)).resolve(relaSource),
      policy
    )

    release(ctx, download) |+| RxClassLoader.load(ctx, client, today())
  }

  /** The names and the ingredient map. The release is recorded only after both tables are written, so a run
    * that fails between them is repeated in full.
    */
  private def release(ctx: RunContext, download: RxNormDownload): StageResult =
    download.fetch() match {
      case Left(message) => throw new IllegalStateException(message)
      case Right(found)
          if ctx.cadence != Cadence.Full && RunManifest.loaded(RxNormNamesLoader.Source)(found.id) =>
        log.info(s"no new release (${found.id} is already loaded)")
        StageResult(0L, 0L, 0L)
      case Right(found) =>
        log.info(s"rxnorm release ${found.id}, sha256 ${found.sha256}")
        val names = RxNormNamesLoader.load(found.rrfPath, ctx)
        val map = IngredientMapBuilder.build(found.rrfPath, ctx)
        RunManifest.record(RxNormNamesLoader.Source, found.id, found.sha256, Some(today()))
        names |+| map
    }
}

object RxNormRawStage {

  /** Folder under `<dataDir>/raw` that keeps the RxClass responses, one sub-folder per `relaSource`. It is
    * not `rxclass`, because `<dataDir>/raw/rxclass` is the Delta table.
    */
  val ResponsesFolder: String = "rxclass_responses"

  def utcToday(): String = LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE)
}
