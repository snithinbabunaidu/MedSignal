package medsignal.raw.labels

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}

import medsignal.common.{
  Cadence,
  Checksum,
  Delta,
  Rejects,
  RunContext,
  RunManifest,
  Settings,
  Stage,
  StageResult,
  Tables
}
import org.apache.spark.sql.types.StructType

/** Loads the JSON Lines of the labels module into `raw.label_section`. */
final class LabelRawStage extends Stage {

  val name: String = "raw.labels"

  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Full)

  private val rejectsSource = "labels.rejects"
  private val rejectsFile = "rejects.jsonl"
  private val sectionsFile = "sections-(.+)\\.jsonl".r

  private final case class Input(path: Path, fileName: String, stamp: String)

  def run(ctx: RunContext): StageResult = {
    val full = ctx.cadence == Cadence.Full
    val folder = Paths.get(Settings.interchangeDir("labels"))
    val schema = readSchema(folder.resolve("label_section.ddl"))
    val done = if (full) Set.empty[String] else RunManifest.loaded(LabelJsonReader.Source)
    val files = sections(folder).filterNot(f => done(f.fileName))

    val result = load(files, schema, full, ctx)
    copyRejects(folder.resolve(rejectsFile), full, ctx)
    if (files.isEmpty) println(s"$name: no new files")
    result
  }

  private def load(files: Seq[Input], schema: StructType, full: Boolean, ctx: RunContext): StageResult = {
    val table = Tables.raw("label_section")
    // every file is checked before anything is written
    val loaded = files.map(f => (f, check(f, schema, ctx)))
    if (full && loaded.nonEmpty) Delta.overwrite(loaded.map(_._2._1.rows).reduce(_ union _), table)
    loaded
      .map { case (file, (data, counts)) =>
        if (!full) Delta.append(data.rows, table)
        if (counts.rowsRejected > 0L) Rejects.write(data.rejects)
        RunManifest.record(
          LabelJsonReader.Source,
          file.fileName,
          Checksum.sha256(file.path.toString),
          Some(file.stamp)
        )
        counts
      }
      .fold(StageResult.monoid.empty)(StageResult.monoid.combine)
  }

  private def check(file: Input, schema: StructType, ctx: RunContext): (Loaded, StageResult) = {
    val data = LabelJsonReader.read(file.path.toString, file.fileName, schema, ctx)
    val counts = StageResult(data.linesIn, data.rows.count(), data.rejects.count())
    if (counts.rowsIn != counts.rowsOut + counts.rowsRejected)
      throw new IllegalStateException(s"$name: ${file.fileName}: lines are not rows plus rejects: $counts")
    (data, counts)
  }

  /** A daily run copies the lines added since the last run, a full run copies all. */
  private def copyRejects(path: Path, full: Boolean, ctx: RunContext): Unit =
    if (Files.exists(path)) {
      val skip =
        if (full) 0L
        else RunManifest.watermark(rejectsSource).flatMap(w => Try(w.toLong).toOption).getOrElse(0L)
      val rejects = LabelJsonReader.readRejects(path.toString, skip, ctx)
      val taken = rejects.count()
      if (taken > 0L) {
        val total = skip + taken
        Rejects.write(rejects)
        RunManifest.record(
          rejectsSource,
          s"$rejectsFile@$total",
          Checksum.sha256(path.toString),
          Some(f"$total%010d")
        )
      }
    }

  private def readSchema(path: Path): StructType =
    Try(Files.readString(path)).toEither.left
      .map(_ => s"cannot read $path: run the labels module first")
      .flatMap(LabelJsonReader.schema)
      .fold(message => throw new IllegalStateException(s"$name: $message"), identity)

  private def sections(folder: Path): Seq[Input] =
    Using.resource(Files.list(folder)) { paths =>
      paths.iterator.asScala.toList
        .flatMap { p =>
          p.getFileName.toString match {
            case fileName @ sectionsFile(stamp) => Some(Input(p, fileName, stamp))
            case _                              => None
          }
        }
        .sortBy(_.fileName)
    }
}
