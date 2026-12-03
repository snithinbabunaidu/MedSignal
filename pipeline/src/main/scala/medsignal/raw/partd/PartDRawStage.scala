package medsignal.raw.partd

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters._
import scala.util.Using

import cats.kernel.CommutativeMonoid
import cats.syntax.all._
import medsignal.common.{
  Cadence,
  Checksum,
  Delta,
  MonoidAggregator,
  Reject,
  Rejects,
  RunContext,
  RunManifest,
  Settings,
  Stage,
  StageResult,
  Tables
}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.slf4j.LoggerFactory

/** One data line after parsing, in a shape Spark can encode. Exactly one of three holds: `rows` came from an
  * `Overall` line (`manufacturerDetail` false, `error` empty), the line was a manufacturer line, or `error`
  * says why the line was rejected.
  */
final case class ParsedLine(
    line: Long,
    raw: String,
    rows: Seq[PartDDrug],
    manufacturerDetail: Boolean,
    error: Option[String]
)

object ParsedLine {
  def from(line: Long, raw: String, result: LineResult): ParsedLine = result match {
    case Rows(rows)         => ParsedLine(line, raw, rows, manufacturerDetail = false, None)
    case ManufacturerDetail => ParsedLine(line, raw, Nil, manufacturerDetail = true, None)
    case Bad(reason)        => ParsedLine(line, raw, Nil, manufacturerDetail = false, Some(reason))
  }
}

/** Line counts of one file, by what happened to the line. */
final case class LineTally(overall: Long, manufacturer: Long, rejected: Long) {
  def total: Long = overall + manufacturer + rejected
}

object LineTally {

  def of(parsed: ParsedLine): LineTally =
    if (parsed.error.isDefined) LineTally(0L, 0L, 1L)
    else if (parsed.manufacturerDetail) LineTally(0L, 1L, 0L)
    else LineTally(1L, 0L, 0L)

  implicit val monoid: CommutativeMonoid[LineTally] = new CommutativeMonoid[LineTally] {
    val empty: LineTally = LineTally(0L, 0L, 0L)

    def combine(x: LineTally, y: LineTally): LineTally =
      LineTally(x.overall + y.overall, x.manufacturer + y.manufacturer, x.rejected + y.rejected)
  }
}

/** Loads the CMS "Medicare Part D Spending by Drug" files in `<dataDir>/raw/partd` into `raw.partd_drug`.
  *
  * The table is replaced on every run. The files are placed by hand; the link changes with each release.
  */
final class PartDRawStage extends Stage {

  val name: String = PartDRawStage.Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    val folder = Settings.rawDir(PartDRawStage.Source)
    PartDRawStage.csvFiles(folder) match {
      case Nil =>
        PartDRawStage.log.warn(s"$name: no file in $folder")
        StageResult(0L, 0L, 0L)
      case files => PartDRawStage.load(ctx, files)
    }
  }
}

object PartDRawStage {

  val Name: String = "raw.partd"

  /** The source name in rejects and in the run manifest, and the folder under `<dataDir>/raw`. */
  val Source: String = "partd"

  private val log = LoggerFactory.getLogger(classOf[PartDRawStage])

  /** One file, read and parsed. `parsed` is persisted; the caller releases it. */
  private[partd] final case class LoadedFile(
      name: String,
      path: String,
      header: PartDHeader,
      parsed: Dataset[ParsedLine],
      tally: LineTally
  )

  /** The `.csv` files directly in `folder`, by name. Empty when the folder does not exist. */
  def csvFiles(folder: String): List[Path] = {
    val dir = Paths.get(folder)
    if (!Files.isDirectory(dir)) Nil
    else
      Using.resource(Files.list(dir)) { entries =>
        entries
          .iterator()
          .asScala
          .filter(p => Files.isRegularFile(p) && p.getFileName.toString.toLowerCase.endsWith(".csv"))
          .toList
          .sortBy(_.getFileName.toString)
      }
  }

  /** Which years to take from which file. Releases overlap: each covers about five years. A year is taken
    * from the newest release that has it, which is the file whose latest year is greatest (the file name
    * decides between two files of the same release).
    */
  def yearsToKeep(yearsByFile: Seq[(String, Seq[Int])]): Map[String, Set[Int]] = {
    val newestFirst = yearsByFile
      .filter(_._2.nonEmpty)
      .sortBy { case (file, years) => (years.max, file) }
      .reverse
    val (kept, _) = newestFirst.foldLeft((Map.empty[String, Set[Int]], Set.empty[Int])) {
      case ((acc, taken), (file, years)) =>
        val mine = years.toSet -- taken
        (acc.updated(file, mine), taken ++ mine)
    }
    yearsByFile.map { case (file, _) => file -> kept.getOrElse(file, Set.empty[Int]) }.toMap
  }

  private def load(ctx: RunContext, files: List[Path]): StageResult = {
    val spark = ctx.spark
    import spark.implicits._

    val loaded = files.map(readFile(spark, _))
    try {
      val keep = yearsToKeep(loaded.map(f => f.name -> f.header.years.map(_.year)))
      val rows = loaded
        .map { f =>
          val years = keep(f.name)
          f.parsed.flatMap(_.rows).filter(row => years(row.year))
        }
        .reduce(_ union _)
      val runId = ctx.runId
      val rejects = loaded
        .map { f =>
          val file = f.name
          f.parsed.flatMap(p => p.error.map(reason => Reject(Source, file, p.line, p.raw, reason, runId)))
        }
        .reduce(_ union _)

      val table = Tables.raw("partd_drug")
      Delta.overwrite(rows, table)
      Rejects.write(rejects)
      loaded.foreach { f =>
        RunManifest.record(Source, f.name, Checksum.sha256(f.path), Some(f.header.latestYear.toString))
        log.info(
          s"$Name: ${f.name}: ${f.tally.total} data lines, ${f.tally.overall} Overall, " +
            s"${f.tally.manufacturer} manufacturer lines skipped, ${f.tally.rejected} rejected; " +
            s"years kept ${keep(f.name).toList.sorted.mkString(", ")}"
        )
      }

      val tally = loaded.map(_.tally).combineAll
      StageResult(
        rowsIn = tally.total,
        rowsOut = spark.read.format("delta").load(table).count(),
        rowsRejected = tally.rejected
      )
    } finally loaded.foreach(_.parsed.unpersist())
  }

  /** Reads one file: the header on the driver, the lines on the executors. Fails when the header lacks a
    * column this task needs, or when the lines do not add up.
    */
  private[partd] def readFile(spark: SparkSession, path: Path): LoadedFile = {
    import spark.implicits._

    val file = path.getFileName.toString
    // zipWithIndex follows file order, so index 0 is the header and the line number is index + 1
    val lines = spark.read.textFile(path.toString).rdd.zipWithIndex()
    val header = lines
      .take(1)
      .headOption
      .toRight("the file is empty")
      .flatMap { case (line, _) => PartDHeader.parse(line) }
      .fold(message => throw new IllegalStateException(s"$Name: $file: $message"), identity)

    val parsed = lines
      .filter { case (_, index) => index > 0 }
      .mapPartitions { it =>
        val parse = PartDLineParser.parser(header) // built on the executor, once per partition
        it.map { case (line, index) => ParsedLine.from(index + 1, line, parse(line)) }
      }
      .toDS()
      .persist()

    val dataLines = lines.count() - 1
    val tally = parsed.map(LineTally.of(_)).select(new MonoidAggregator[LineTally].toColumn).head()
    if (dataLines != tally.total) {
      parsed.unpersist()
      throw new IllegalStateException(
        s"$Name: $file: $dataLines data lines, but ${tally.overall} Overall + ${tally.manufacturer} " +
          s"manufacturer + ${tally.rejected} rejected = ${tally.total}"
      )
    }
    LoadedFile(file, path.toString, header, parsed, tally)
  }
}
