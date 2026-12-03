package medsignal.download.faers

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}

import scala.jdk.CollectionConverters._
import scala.util.Try

/** One downloaded zip.
  *
  * @param quarter
  *   for example `2024Q3`
  * @param zipFile
  *   the file name under `zips/`
  * @param downloadedAt
  *   ISO-8601, UTC
  * @param files
  *   the names unpacked into the quarter's folder
  */
final case class ManifestRow(
    quarter: String,
    url: String,
    zipFile: String,
    bytes: Long,
    sha256: String,
    downloadedAt: String,
    files: Seq[String]
)

/** The record of what has been downloaded: a tab-separated file next to the downloads.
  *
  * It is not the Delta table `run_manifest`. That one records what has been loaded into the raw tables and is
  * written by the stage that loads them.
  */
object FaersManifest {

  val Header: String =
    Seq("quarter", "url", "zipFile", "bytes", "sha256", "downloadedAt", "files").mkString("\t")

  /** The rows of the file. A missing file means nothing has been downloaded. */
  def read(path: Path): Either[String, Seq[ManifestRow]] =
    if (!Files.exists(path)) Right(Seq.empty)
    else
      Try(Files.readAllLines(path, UTF_8).asScala.toList).toEither.left
        .map(e => s"cannot read $path: ${e.getMessage}")
        .flatMap {
          case Nil                             => Right(Seq.empty)
          case header :: _ if header != Header => Left(s"$path: unexpected header '$header'")
          case _ :: lines                      =>
            sequence(lines.zipWithIndex.map { case (line, i) => parseLine(path, i + 2, line) })
        }

  /** Replaces the file in one step: the rows go to a temporary file, which is then renamed over it. */
  def write(path: Path, rows: Seq[ManifestRow]): Either[String, Unit] =
    Try {
      Option(path.getParent).foreach(Files.createDirectories(_))
      val temporary = path.resolveSibling(s"${path.getFileName}.tmp")
      val lines = Header +: rows.sortBy(_.quarter).map(format)
      Files.write(temporary, lines.asJava, UTF_8)
      Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
      ()
    }.toEither.left.map(e => s"cannot write $path: ${e.getMessage}")

  private def format(row: ManifestRow): String =
    Seq(
      row.quarter,
      row.url,
      row.zipFile,
      row.bytes.toString,
      row.sha256,
      row.downloadedAt,
      row.files.mkString(",")
    )
      .mkString("\t")

  private def parseLine(path: Path, number: Int, line: String): Either[String, ManifestRow] =
    line.split("\t", -1).toList match {
      case List(quarter, url, zipFile, bytes, sha256, downloadedAt, files) =>
        bytes.toLongOption
          .toRight(s"$path line $number: bytes is not a number: '$bytes'")
          .map(n =>
            ManifestRow(
              quarter,
              url,
              zipFile,
              n,
              sha256,
              downloadedAt,
              files.split(",").toSeq.filter(_.nonEmpty)
            )
          )
      case other => Left(s"$path line $number: expected 7 fields, found ${other.length}")
    }

  private def sequence[A](results: Seq[Either[String, A]]): Either[String, Seq[A]] =
    results.foldRight(Right(Nil): Either[String, List[A]])((result, acc) =>
      for (a <- result; rest <- acc) yield a :: rest
    )
}
