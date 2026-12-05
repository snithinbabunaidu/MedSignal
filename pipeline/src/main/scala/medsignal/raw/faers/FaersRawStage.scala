package medsignal.raw.faers

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters._
import scala.reflect.runtime.universe.TypeTag
import scala.util.Using

import cats.data.ValidatedNel
import cats.syntax.all._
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
import medsignal.download.faers.FaersManifest
import org.apache.spark.sql.Dataset
import org.slf4j.LoggerFactory

/** A raw table and the file or files of a quarter that feed it. */
final case class TableFiles(name: String, files: Seq[String], layout: Layout, required: Seq[String])

/** A quarter that is ready to load: its five files are there and its zip checksum is known. */
final case class QuarterPlan(quarter: String, folder: Path, checksum: String, deletedFiles: Seq[String])

/** Loads the FAERS quarters in `<dataDir>/raw/faers/<quarter>/` into the six raw tables, each partitioned by
  * quarter.
  *
  * Under `Full` every quarter on disk is loaded; otherwise only the quarters the run manifest does not have.
  * Loading a quarter replaces that quarter's partition, so a re-run cannot duplicate rows. A quarter is
  * recorded in the run manifest after all of its tables are written; the quarters before a failure stay
  * loaded and recorded.
  */
final class FaersRawStage extends Stage {

  import FaersRawStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    val root = Paths.get(Settings.rawDir(FaersFileLoader.Source))
    val onDisk = quartersOnDisk(root)
    val todo = ctx.cadence match {
      case Cadence.Full => onDisk
      case _            =>
        val done = RunManifest.loaded(FaersFileLoader.Source)
        onDisk.filterNot(done)
    }
    if (todo.isEmpty) {
      log.info(s"$Name: no new quarters")
      StageResult(0L, 0L, 0L)
    } else {
      val counts = load(ctx, todo)
      val total = FaersAccounting.totals(counts)
      log.info(s"$Name: ${todo.length} quarters loaded\n${FaersAccounting.totalsMarkdown(counts)}")
      StageResult(total.linesIn, total.rows, total.rejects, todo.lastOption)
    }
  }
}

object FaersRawStage {

  val Name: String = "raw.faers"

  /** The download manifest that I1 keeps next to the quarter folders. */
  val ManifestFile: String = "manifest.tsv"

  private val log = LoggerFactory.getLogger(classOf[FaersRawStage])

  private val QuarterFolder = """\d{4}Q[1-4]""".r

  val Demo: TableFiles = TableFiles("faers_demo", Seq("DEMO.txt"), Layout.Table, FaersLineParsers.DemoColumns)
  val Drug: TableFiles = TableFiles("faers_drug", Seq("DRUG.txt"), Layout.Table, FaersLineParsers.DrugColumns)
  val Reac: TableFiles = TableFiles("faers_reac", Seq("REAC.txt"), Layout.Table, FaersLineParsers.ReacColumns)
  val Outc: TableFiles = TableFiles("faers_outc", Seq("OUTC.txt"), Layout.Table, FaersLineParsers.OutcColumns)
  val Indi: TableFiles = TableFiles("faers_indi", Seq("INDI.txt"), Layout.Table, FaersLineParsers.IndiColumns)

  /** `DELETED.txt` is the list of one quarter; `DELETED_ALL.txt` (2019Q1 only) is every case deleted before
    * then. A quarter may have neither.
    */
  val Deleted: TableFiles = TableFiles(
    "faers_deleted",
    Seq("DELETED.txt", "DELETED_ALL.txt"),
    Layout.IdList,
    FaersLineParsers.DeletedColumns
  )

  /** The five tables every quarter must have. */
  val Required: Seq[TableFiles] = Seq(Demo, Drug, Reac, Outc, Indi)

  val AllTables: Seq[TableFiles] = Required :+ Deleted

  /** The sub-folders of `root` named like a quarter, in ascending order. Empty when `root` does not exist. */
  def quartersOnDisk(root: Path): Seq[String] =
    if (!Files.isDirectory(root)) Seq.empty
    else
      Using.resource(Files.list(root)) { entries =>
        entries
          .iterator()
          .asScala
          .filter(p => Files.isDirectory(p))
          .map(_.getFileName.toString)
          .filter(QuarterFolder.matches)
          .toList
          .sorted
      }

  /** Checks that each quarter can be loaded. Every problem of every quarter is collected. */
  def plan(root: Path, quarters: Seq[String]): ValidatedNel[String, List[QuarterPlan]] =
    FaersManifest.read(root.resolve(ManifestFile)) match {
      case Left(message) => message.invalidNel
      case Right(rows)   =>
        val checksums = rows.map(row => row.quarter -> row.sha256).toMap
        quarters.toList.traverse(planQuarter(root, _, checksums))
    }

  private def planQuarter(
      root: Path,
      quarter: String,
      checksums: Map[String, String]
  ): ValidatedNel[String, QuarterPlan] = {
    val folder = root.resolve(quarter)
    def present(file: String): Boolean = Files.isRegularFile(folder.resolve(file))
    val files = Required
      .flatMap(_.files)
      .toList
      .traverse_(file =>
        if (present(file)) ().validNel[String] else s"$quarter: missing $file".invalidNel[Unit]
      )
    val checksum = checksums.get(quarter).toValidNel(s"$quarter: no row in $ManifestFile")
    (files, checksum).mapN((_, sum) => QuarterPlan(quarter, folder, sum, Deleted.files.filter(present)))
  }

  /** Loads the given quarters, in the order given, into the six raw tables, and records each in the run
    * manifest. Every quarter is checked before any is loaded, and every problem is reported in one failure.
    * The stage calls this; so does the incremental load, for one new quarter at a time.
    */
  def load(ctx: RunContext, quarters: Seq[String]): List[FileCount] = {
    val root = Paths.get(Settings.rawDir(FaersFileLoader.Source))
    val plans = plan(root, quarters).fold(
      problems => throw new IllegalStateException(s"$Name: ${problems.toList.mkString("; ")}"),
      identity
    )
    plans.flatMap(loadQuarter(ctx, _))
  }

  private def loadQuarter(ctx: RunContext, plan: QuarterPlan): List[FileCount] = {
    val counts = List(
      loadTable(ctx, plan, Demo)(FaersLineParsers.demo),
      loadTable(ctx, plan, Drug)(FaersLineParsers.drug),
      loadTable(ctx, plan, Reac)(FaersLineParsers.reac),
      loadTable(ctx, plan, Outc)(FaersLineParsers.outc),
      loadTable(ctx, plan, Indi)(FaersLineParsers.indi)
    ) ++ loadDeleted(ctx, plan)
    RunManifest.record(FaersFileLoader.Source, plan.quarter, plan.checksum, Some(plan.quarter))
    counts.foreach(c =>
      log.info(s"$Name: ${c.file}: ${c.linesIn} lines, ${c.rows} rows, ${c.rejects} rejects")
    )
    counts
  }

  private def loadTable[T <: Product: TypeTag](ctx: RunContext, plan: QuarterPlan, table: TableFiles)(
      mk: (String, String) => String => Either[String, T]
  ): FileCount = {
    val loaded = read(ctx, plan, table, table.files.head)(mk)
    try {
      val count = checked(loaded.count)
      store(loaded.rows, table.name)
      if (count.rejects > 0L) Rejects.write(loaded.rejects)
      count
    } finally loaded.release()
  }

  /** Both deleted lists of a quarter go to the same partition, so their rows are written together: a second
    * write would replace the first.
    */
  private def loadDeleted(ctx: RunContext, plan: QuarterPlan): List[FileCount] =
    plan.deletedFiles.toList match {
      case Nil   => Nil
      case files =>
        val loaded = files.map(read(ctx, plan, Deleted, _)(FaersLineParsers.deleted))
        try {
          val counts = loaded.map(l => checked(l.count))
          store(loaded.map(_.rows).reduce(_ union _), Deleted.name)
          loaded.foreach(l => if (l.count.rejects > 0L) Rejects.write(l.rejects))
          counts
        } finally loaded.foreach(_.release())
    }

  private def read[T <: Product: TypeTag](
      ctx: RunContext,
      plan: QuarterPlan,
      table: TableFiles,
      file: String
  )(
      mk: (String, String) => String => Either[String, T]
  ): FaersFileLoader.Loaded[T] =
    FaersFileLoader.load[T](
      plan.folder.resolve(file).toString,
      s"${plan.quarter}/$file",
      plan.quarter,
      table.name,
      table.layout,
      table.required,
      ctx
    )(mk)

  /** A file whose lines do not add up is not written. */
  private def checked(count: FileCount): FileCount =
    FaersAccounting
      .check(count)
      .fold(message => throw new IllegalStateException(s"$Name: $message"), identity)

  /** Replaces the quarter's partition. The rows are gathered into a few files per quarter first; they come
    * from the cache, so this does not slow the parsing down.
    */
  private def store[T](rows: Dataset[T], table: String): Unit =
    Delta.overwrite(
      rows.coalesce(Settings.int("medsignal.faers.raw.filesPerQuarter", 4)),
      Tables.raw(table),
      Seq("quarter")
    )
}
