package medsignal.common

import java.time.{LocalDateTime, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.UUID

import cats.kernel.CommutativeMonoid
import org.apache.spark.sql.SparkSession

/** How often a stage runs. There is no monthly cadence. */
sealed trait Cadence

object Cadence {
  case object Daily extends Cadence
  case object Weekly extends Cadence
  case object Quarterly extends Cadence
  case object Full extends Cadence

  val all: Seq[Cadence] = Seq(Daily, Weekly, Quarterly, Full)

  /** The lower-case name used on the command line and in `run_metrics`. */
  def name(cadence: Cadence): String = cadence.toString.toLowerCase

  /** Case-insensitive. */
  def parse(s: String): Either[String, Cadence] =
    all
      .find(c => name(c) == s.trim.toLowerCase)
      .toRight(s"unknown cadence '$s' (expected one of ${all.map(name).mkString(", ")})")
}

/** What every stage of one run shares. */
final case class RunContext(spark: SparkSession, runId: String, cadence: Cadence, asOfQuarter: Option[String])

object RunContext {

  private val RunIdKey = "medsignal.runId"
  private val CadenceKey = "medsignal.cadence"
  private val AdHoc = "adhoc"
  private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

  /**
   * Starts a run: a new run id (`yyyyMMdd-HHmmss` in UTC plus six random hex characters), stored with
   * the cadence in the session so that `RunMetrics` can read them.
   */
  def start(spark: SparkSession, cadence: Cadence, asOfQuarter: Option[String] = None): RunContext = {
    val runId = s"${LocalDateTime.now(ZoneOffset.UTC).format(stamp)}-${UUID.randomUUID().toString.take(6)}"
    spark.conf.set(RunIdKey, runId)
    spark.conf.set(CadenceKey, Cadence.name(cadence))
    RunContext(spark, runId, cadence, asOfQuarter)
  }

  /** The run id of the session, or `adhoc` outside a run. */
  def currentRunId(spark: SparkSession): String = spark.conf.getOption(RunIdKey).getOrElse(AdHoc)

  /** The cadence of the session, or `adhoc` outside a run. */
  def currentCadence(spark: SparkSession): String = spark.conf.getOption(CadenceKey).getOrElse(AdHoc)
}

/**
 * The counts a stage reports. `newestSourceDate` is the newest date found in the source data, as a
 * sortable string, when the stage knows it.
 */
final case class StageResult(
    rowsIn: Long,
    rowsOut: Long,
    rowsRejected: Long,
    newestSourceDate: Option[String] = None
)

object StageResult {

  /** Adds the three counts and keeps the later date, so the totals of a run are `results.combineAll`. */
  implicit val monoid: CommutativeMonoid[StageResult] = new CommutativeMonoid[StageResult] {
    val empty: StageResult = StageResult(0L, 0L, 0L, None)

    def combine(x: StageResult, y: StageResult): StageResult =
      StageResult(
        x.rowsIn + y.rowsIn,
        x.rowsOut + y.rowsOut,
        x.rowsRejected + y.rowsRejected,
        later(x.newestSourceDate, y.newestSourceDate)
      )

    private def later(x: Option[String], y: Option[String]): Option[String] =
      (x.toSeq ++ y.toSeq).sorted.lastOption
  }
}

/**
 * Every pipeline stage implements this. A stage is a class with a public no-argument constructor,
 * registered by a file `stages/<name>.conf`. It returns its counts and never records metrics itself;
 * `StageRunner.run` does that.
 */
trait Stage {

  /** For example `clean.case`. */
  def name: String

  def cadences: Set[Cadence]

  def run(ctx: RunContext): StageResult
}
