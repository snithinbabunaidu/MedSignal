package medsignal.download

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption}
import scala.jdk.CollectionConverters.*
import scala.util.Try

final case class ManifestRow(
    setId: String,
    version: Int,
    rxcui: String,
    ingredient: String,
    publishedDate: String,
    bytes: Long,
    sha256: String,
    downloadedAt: String,
    file: String
)

/** The list of saved label versions, kept as a tab-separated file. */
object LabelManifest:

  private val header =
    Seq("setId", "version", "rxcui", "ingredient", "publishedDate", "bytes", "sha256", "downloadedAt", "file")

  /** No file means no rows. */
  def read(path: Path): Either[String, Seq[ManifestRow]] =
    readTsv(path, header).flatMap { rows =>
      rows.foldLeft[Either[String, Seq[ManifestRow]]](Right(Vector.empty)) { (acc, row) =>
        acc.flatMap(done => parse(row).toRight(s"bad row in $path: ${row.mkString("|")}").map(done :+ _))
      }
    }

  def write(path: Path, rows: Iterable[ManifestRow]): Either[String, Unit] =
    writeTsv(
      path,
      header,
      rows.map { r =>
        Seq(
          r.setId,
          r.version.toString,
          r.rxcui,
          r.ingredient,
          r.publishedDate,
          r.bytes.toString,
          r.sha256,
          r.downloadedAt,
          r.file
        )
      }
    )

  private def parse(row: Seq[String]): Option[ManifestRow] = row match
    case Seq(setId, version, rxcui, ingredient, date, bytes, sha, at, file) =>
      for
        v <- version.toIntOption
        b <- bytes.toLongOption
      yield ManifestRow(setId, v, rxcui, ingredient, date, b, sha, at, file)
    case _ => None

  private[download] def readTsv(path: Path, header: Seq[String]): Either[String, Seq[Seq[String]]] =
    if !Files.exists(path) then Right(Nil)
    else
      Try(Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toSeq).toEither.left
        .map(e => s"cannot read $path: $e")
        .flatMap { lines =>
          Either.cond(
            lines.headOption.contains(header.mkString("\t")),
            lines.drop(1).map(_.split("\t", -1).toSeq),
            s"$path has an unexpected header"
          )
        }

  /** Written to a temporary file that then replaces the old one. */
  private[download] def writeTsv(
      path: Path,
      header: Seq[String],
      rows: Iterable[Seq[String]]
  ): Either[String, Unit] =
    Try {
      Files.createDirectories(path.getParent)
      val temporary = path.resolveSibling(s"${path.getFileName}.tmp")
      val lines = (Iterator(header) ++ rows.iterator).map(_.map(_.replaceAll("[\t\r\n]", " ")).mkString("\t"))
      Files.write(temporary, lines.toSeq.asJava, StandardCharsets.UTF_8)
      Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      ()
    }.toEither.left.map(e => s"cannot write $path: $e")
