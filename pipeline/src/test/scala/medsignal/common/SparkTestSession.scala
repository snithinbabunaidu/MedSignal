package medsignal.common

import java.nio.file.{Files, Path, Paths}
import java.util.Comparator

import scala.util.Using

import com.typesafe.config.ConfigFactory
import org.apache.spark.sql.SparkSession
import org.scalatest.{BeforeAndAfterAll, Suite}

/** ScalaTest mixin for Spark tests: a `local[2]` session with Delta, and a fresh data folder per suite that
  * `Settings.dataDir` points at.
  *
  * The session is shared across suites and is not stopped per suite. This relies on tests running forked and
  * one suite at a time, which the build sets.
  */
trait SparkTestSession extends BeforeAndAfterAll { self: Suite =>

  implicit lazy val spark: SparkSession = SparkSession
    .builder()
    .master("local[2]")
    .appName("medsignal-test")
    .config("spark.sql.extensions", "io.delta.sql.DeltaSparkSessionExtension")
    .config("spark.sql.catalog.spark_catalog", "org.apache.spark.sql.delta.catalog.DeltaCatalog")
    .config("spark.sql.warehouse.dir", Files.createTempDirectory("medsignal-warehouse").toString)
    .config("spark.sql.shuffle.partitions", "2")
    .config("spark.sql.session.timeZone", "UTC")
    .config("spark.ui.enabled", "false")
    .getOrCreate()

  private lazy val tempDataDir: Path = Files.createTempDirectory("medsignal-data")

  /** A fresh temporary folder for this suite. */
  def dataDir: Path = tempDataDir

  def testContext(cadence: Cadence = Cadence.Full, asOfQuarter: Option[String] = None): RunContext =
    RunContext.start(spark, cadence, asOfQuarter)

  /** The absolute path of a test resource, for example `resource("I2/drug.txt")`. */
  def resource(path: String): String =
    Option(getClass.getClassLoader.getResource(path))
      .map(url => Paths.get(url.toURI).toString)
      .getOrElse(throw new IllegalArgumentException(s"no test resource $path"))

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    System.setProperty("medsignal.dataDir", dataDir.toString)
    ConfigFactory.invalidateCaches()
    SparkSession.setActiveSession(spark)
  }

  override protected def afterAll(): Unit =
    try {
      System.clearProperty("medsignal.dataDir")
      ConfigFactory.invalidateCaches()
      Using.resource(Files.walk(dataDir))(
        _.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.delete(p))
      )
    } finally super.afterAll()
}
