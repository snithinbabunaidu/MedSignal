package medsignal.spl

import com.phasmidsoftware.xmldoc.json.{JsonLines, SparkSchema}
import io.circe.Encoder

import java.io.BufferedWriter
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption, StandardOpenOption}
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}

/** What became of one label version. */
final case class Converted(setId: String, version: Int, status: String, sections: Int, outputFile: String)

/** The files in the interchange folder. */
final class LabelWriter(folder: Path):

  private val convertedFile = folder.resolve("converted.tsv")
  private val rejectsFile = folder.resolve("rejects.jsonl")
  private val header = Seq("setId", "version", "status", "sections", "outputFile").mkString("\t")

  def readConverted(): Either[String, Seq[Converted]] =
    if !Files.exists(convertedFile) then Right(Nil)
    else
      attempt("read converted.tsv")(Files.readAllLines(convertedFile).asScala.toSeq).flatMap { lines =>
        lines.drop(1).foldLeft[Either[String, Seq[Converted]]](Right(Vector.empty)) { (acc, line) =>
          acc.flatMap(done => parse(line).toRight(s"bad row in converted.tsv: $line").map(done :+ _))
        }
      }

  /** A sections file that is not in converted.tsv comes from a run that stopped halfway. Going on would write
    * its labels to a second file.
    */
  def checkComplete(converted: Seq[Converted]): Either[String, Unit] =
    val recorded = converted.map(_.outputFile).toSet
    attempt("list the output")(outputFiles().map(_.getFileName.toString).filterNot(recorded)).flatMap {
      case Nil  => Right(())
      case left => Left(s"not in converted.tsv, from a run that stopped: ${left.mkString(", ")}")
    }

  def deleteAll(): Either[String, Unit] = attempt("delete old output") {
    (outputFiles() ++ Seq(convertedFile, rejectsFile)).foreach(p => Files.deleteIfExists(p))
  }

  def writeSchema(): Either[String, Unit] = attempt("write the schema") {
    Files.createDirectories(folder)
    Files.writeString(folder.resolve("label_section.ddl"), SparkSchema.ddl[LabelSection] + "\n")
    ()
  }

  /** Streams records to a .part file. `body` gets the function that writes them. */
  def withPart[T](name: String)(body: (Seq[LabelSection] => Unit) => T): Either[String, T] =
    attempt(s"write $name") {
      Files.createDirectories(folder)
      Using.resource(Files.newBufferedWriter(part(name), StandardCharsets.UTF_8)) { out =>
        body(records => records.foreach(r => line(out, r)))
      }
    }

  /** Makes a run's output visible: rejects, then the sections file, then the record of what was converted. */
  def finish(
      name: String,
      earlier: Seq[Converted],
      added: Seq[Converted],
      rejects: Seq[LabelReject]
  ): Either[String, Unit] = attempt(s"finish $name") {
    if rejects.nonEmpty then
      Using.resource(
        Files.newBufferedWriter(
          rejectsFile,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND
        )
      )(out => rejects.foreach(line(out, _)))
    if added.exists(_.status == "ok") then move(part(name), folder.resolve(name))
    else Files.deleteIfExists(part(name))
    val rows = (earlier ++ added).map { c =>
      Seq(c.setId, c.version.toString, c.status, c.sections.toString, c.outputFile).mkString("\t")
    }
    val temporary = part("converted.tsv")
    Files.write(temporary, (header +: rows).asJava, StandardCharsets.UTF_8)
    move(temporary, convertedFile)
  }

  private def part(name: String): Path = folder.resolve(s"$name.part")

  private def move(from: Path, to: Path): Unit =
    Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    ()

  private def line[T: Encoder](out: BufferedWriter, value: T): Unit =
    out.write(JsonLines.line(value))
    out.write("\n")

  private def outputFiles(): Seq[Path] =
    if !Files.isDirectory(folder) then Nil
    else
      Using.resource(Files.list(folder)) {
        _.iterator.asScala
          .filter(p => p.getFileName.toString.matches("sections-.*\\.jsonl"))
          .toList
          .sortBy(_.toString)
      }

  private def parse(row: String): Option[Converted] = row.split("\t", -1) match
    case Array(setId, version, status, sections, file) =>
      for
        v <- version.toIntOption
        n <- sections.toIntOption
      yield Converted(setId, v, status, n, file)
    case _ => None

  private def attempt[T](what: String)(body: => T): Either[String, T] =
    Try(body).toEither.left.map(e => s"cannot $what: $e")
