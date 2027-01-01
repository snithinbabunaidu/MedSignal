package medsignal.raw.faers

import java.nio.file.{Files, Path, Paths}

import medsignal.common.{Cadence, Delta, RunContext, Settings, Stage, StageResult, Tables}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, lit, trim, upper}
import org.slf4j.LoggerFactory

/** Who sent one report version. Row of `raw.faers_sender`, partitioned by `quarter`.
  *
  * @param sender
  *   `mfr_sndr` of the DEMO file, upper-cased: the manufacturer or authority that sent the report
  */
final case class FaersSender(primaryid: Long, sender: String, quarter: String)

/** Loads the sender column of every DEMO file on disk into `raw.faers_sender`. It is read on its own, so that
  * a machine with raw tables loaded before this column was wanted does not have to load them again. A DEMO
  * row without a usable `primaryid` or with a blank sender is left out: `raw.faers` accounts for every line
  * of the same file.
  */
final class FaersSenderStage extends Stage {

  import FaersSenderStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    val root = Paths.get(Settings.rawDir(FaersFileLoader.Source))
    val files: Seq[(String, Path)] = FaersRawStage
      .quartersOnDisk(root)
      .map(q => q -> root.resolve(q).resolve("DEMO.txt"))
      .filter { case (_, file) => Files.isRegularFile(file) }
    if (files.isEmpty) {
      log.info(s"$Name: no DEMO files under $root")
      StageResult(0L, 0L, 0L)
    } else {
      val all = files.map { case (q, file) => read(file.toString, q) }.reduce(_ union _)
      Delta.overwrite(all, TablePath, Seq("quarter"))
      val written = spark.read.format("delta").load(TablePath).count()
      log.info(s"$Name: $written report versions with a sender from ${files.length} quarters")
      StageResult(written, written, 0L)
    }
  }

  private def read(file: String, quarter: String)(implicit spark: SparkSession): Dataset[FaersSender] = {
    import spark.implicits._
    spark.read
      .option("sep", "$")
      .option("header", "true")
      .option("quote", "")
      .csv(file)
      .select(
        col("primaryid").cast("long").as("primaryid"),
        upper(trim(col("mfr_sndr"))).as("sender"),
        lit(quarter).as("quarter")
      )
      .where(col("primaryid").isNotNull && col("sender").isNotNull && col("sender") =!= "")
      .as[FaersSender]
  }
}

object FaersSenderStage {

  val Name: String = "raw.faers_sender"

  def TablePath: String = Tables.raw("faers_sender")

  private val log = LoggerFactory.getLogger(classOf[FaersSenderStage])
}
