package medsignal.quality

import java.sql.Timestamp
import java.time.{Instant, ZoneOffset}

import cats.syntax.all._
import medsignal.common.{Cadence, Delta, RunContext, RunMetric, Settings, Stage, StageResult, Tables}
import org.apache.spark.sql.SparkSession
import org.slf4j.LoggerFactory

/** The stage `quality.checks`: runs every check, appends every result to `check_result`, then fails the run
  * when a check failed. It runs after the data stages and before publishing, so bad data stops here.
  *
  * A table or class that does not exist yet gives `skipped` results, never a failure, so this stage can be
  * merged before the tables it checks.
  *
  * @param settings
  *   the limits and the tables to check; the no-argument constructor reads them from `Settings.config`
  * @param clock
  *   the time of the run: the stamp on every result and the date freshness is measured from
  */
class QualityStage(settings: () => Either[String, QualitySettings], clock: () => Instant) extends Stage {

  def this() = this(() => QualitySettings.fromConfig(Settings.config), () => Instant.now())

  val name: String = QualityStage.Name

  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Weekly, Cadence.Quarterly, Cadence.Full)

  private val log = LoggerFactory.getLogger(classOf[QualityStage])

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val now = clock()
    val run = CheckRun(ctx.runId, Timestamp.from(now))

    // a mistake in the configuration is found here, before any check runs
    val (limits, tables) = (for {
      read <- settings()
      located <- read.tables.toList.traverse(spec => TableSpec.path(spec.table).map(path => spec -> path))
    } yield (read, located))
      .fold(problem => throw new IllegalArgumentException(s"$name: $problem"), identity)

    val resultPath = Tables.ops(QualityStage.ResultTable)
    val previous = Checks.previousRowCounts(Delta.readOrEmpty[CheckResult](resultPath), ctx.runId)
    val metrics = Delta.readOrEmpty[RunMetric](Tables.ops(Checks.MetricsTable))
    def stored(name: String) =
      Some(Tables.ops(name)).filter(Delta.exists).map(path => spark.read.format("delta").load(path))
    val scores = stored(Checks.ScoreTable)

    val results =
      tables.flatMap { case (spec, path) => tableChecks(run, spec, path, previous, limits.rowCount) } ++
        Checks.rejects(run, metrics, limits.rejects) ++
        Checks.freshness(run, metrics, limits.maxAgeDays, now.atZone(ZoneOffset.UTC).toLocalDate) ++
        Checks.extraction(run, scores, limits.extraction) ++
        Checks.ai(run, stored(Checks.AiReadTable), stored(Checks.AiScoreTable), limits.ai)

    // every result is written, passes included, before the run is failed
    Delta.append(results.toDS(), resultPath)
    results.filter(_.warned).foreach(r => log.warn(s"$name: ${r.line}"))

    val failures = results.filter(_.failed)
    if (failures.nonEmpty) throw new QualityCheckFailed(failures)

    StageResult(rowsIn = results.count(!_.skipped).toLong, rowsOut = results.length.toLong, rowsRejected = 0L)
  }

  /** `schema`, `row_count` and `keys` for one table, or three `skipped` rows when it does not exist. */
  private def tableChecks(
      run: CheckRun,
      spec: TableSpec,
      path: String,
      previous: Map[String, Double],
      limits: RowCountLimits
  )(implicit spark: SparkSession): Seq[CheckResult] =
    if (!Delta.exists(path))
      Checks.perTable.map(check => run.skipped(check, spec.table, s"table ${spec.table} does not exist"))
    else {
      val rows = spark.read.format("delta").load(path)
      Checks.schema(run, spec.table, rows.schema, spec.expectedSchema) ++
        Checks.rowCount(run, spec.table, rows.count(), previous.get(spec.table), limits) ++
        Checks.keys(run, spec.table, rows, spec.keys)
    }
}

object QualityStage {
  val Name: String = "quality.checks"

  /** Under `Tables.ops`. */
  val ResultTable: String = "check_result"
}
