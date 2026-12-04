package medsignal.spl

import medsignal.download.LabelManifest

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import scala.util.Try

final case class ConvertSummary(read: Int, ok: Int, rejected: Int, records: Int, byLoinc: Map[String, Int]):
  def report: String =
    (s"files read=$read labels ok=$ok labels rejected=$rejected records=$records" +:
      byLoinc.toSeq.sorted.map((code, n) => s"$code: $n")).mkString("\n")

/** Converts the downloaded labels that have not been converted yet. */
object SplToJsonLines:

  private final case class Progress(
      added: Vector[Converted],
      rejects: Vector[LabelReject],
      byLoinc: Map[String, Int]
  )

  private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

  def run(dataDir: Path, all: Boolean, now: LocalDateTime): Either[String, ConvertSummary] =
    val input = dataDir.resolve("raw").resolve("dailymed")
    val writer = new LabelWriter(dataDir.resolve("interchange").resolve("labels"))
    for
      manifest <- LabelManifest.read(input.resolve("manifest.tsv"))
      _ <- if all then writer.deleteAll() else Right(())
      earlier <- writer.readConverted()
      _ <- writer.checkComplete(earlier)
      _ <- writer.writeSchema()
      done = earlier.map(c => (c.setId, c.version)).toSet
      todo = manifest
        .filterNot(r => done((r.setId, r.version)))
        .distinctBy(r => (r.setId, r.version))
        .sortBy(r => (r.setId, r.version))
      summary <-
        if todo.isEmpty then Right(ConvertSummary(0, 0, 0, 0, Map.empty))
        else
          val name = s"sections-${now.format(stamp)}.jsonl"
          for
            _ <- Either.cond(!earlier.exists(_.outputFile == name), (), s"$name is already there")
            p <- writer.withPart(name) { write =>
              todo.foldLeft(Progress(Vector.empty, Vector.empty, Map.empty)) { (p, r) =>
                convert(input, r.file) match
                  case Right(records) =>
                    write(records)
                    Progress(
                      p.added :+ Converted(r.setId, r.version, "ok", records.size, name),
                      p.rejects,
                      records.foldLeft(p.byLoinc)((m, s) => m.updated(s.loinc, m.getOrElse(s.loinc, 0) + 1))
                    )
                  case Left(reject) =>
                    p.copy(
                      added = p.added :+ Converted(r.setId, r.version, "rejected", 0, ""),
                      rejects = p.rejects :+ reject
                    )
              }
            }
            _ <- writer.finish(name, earlier, p.added, p.rejects)
          yield ConvertSummary(
            todo.size,
            p.added.count(_.status == "ok"),
            p.rejects.size,
            p.added.map(_.sections).sum,
            p.byLoinc
          )
    yield summary

  private def convert(input: Path, file: String): Either[LabelReject, Seq[LabelSection]] =
    Try(new String(Files.readAllBytes(input.resolve(file)), StandardCharsets.UTF_8)).toEither.left
      .map(e => LabelReject(file, s"unreadable file: ${e.getClass.getSimpleName}", ""))
      .flatMap(xml => SplExtractor.extract(file, xml.stripPrefix("﻿")))

  private final case class Args(dataDir: Path, all: Boolean)

  private def parse(args: List[String], done: Args): Either[String, Args] = args match
    case Nil                         => Right(done)
    case "--data-dir" :: dir :: rest => parse(rest, done.copy(dataDir = Paths.get(dir)))
    case "--all" :: rest             => parse(rest, done.copy(all = true))
    case other :: _                  => Left(s"unknown or incomplete option: $other")

  def main(args: Array[String]): Unit =
    val default =
      sys.props.get("medsignal.dataDir").orElse(sys.env.get("MEDSIGNAL_DATA_DIR")).getOrElse("data")
    parse(args.toList, Args(Paths.get(default), all = false))
      .flatMap(a => run(a.dataDir, a.all, LocalDateTime.now)) match
      case Right(summary) => println(summary.report)
      case Left(message)  =>
        Console.err.println(message)
        sys.exit(1)
