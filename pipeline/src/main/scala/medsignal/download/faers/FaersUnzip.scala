package medsignal.download.faers

import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.zip.ZipFile

import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}

/** Picks the data files out of a FAERS quarterly zip and unpacks them under normalized names. */
object FaersUnzip {

  /** The tables every quarter must have. */
  val Tables: Seq[String] = Seq("DEMO", "DRUG", "REAC", "OUTC", "INDI")

  /** The cases deleted in that quarter. */
  val DeletedFile: String = "DELETED.txt"

  /** Every case deleted up to that quarter. Only the 2019Q1 zip has one. */
  val AllDeletedFile: String = "DELETED_ALL.txt"

  // "_new" is a reissued file: the 2018Q1 zip holds DEMO18Q1_new.txt and no DEMO18Q1.txt
  private val TableFile = """(?i)^(DEMO|DRUG|REAC|OUTC|INDI)\d{2}Q[1-4](?:_new)?\.txt$""".r

  /** The name an entry is unpacked under, or `None` for an entry that is not unpacked.
    *
    * Folder and letter case vary between quarters (`ascii/DEMO14Q3.txt`, `ASCII/demo15q1.txt`), so only the
    * base name is matched, ignoring case. A text file whose path contains "delete" is a list of deleted
    * cases: the quarter's own (`Deleted/DELETE26Q3.txt`, `deleted/ADR19Q1DeletedCases.txt`), or, when its
    * name starts with "all", the list of every case deleted so far (`deleted/AllDeletedCases.txt`). The
    * source and therapy files and the documents are left in the zip.
    */
  def classify(entryName: String): Option[String] = {
    val baseName = entryName.split('/').last
    baseName match {
      case TableFile(table) => Some(s"${table.toUpperCase}.txt")
      case _ if baseName.toLowerCase.endsWith(".txt") && entryName.toLowerCase.contains("delete") =>
        Some(if (baseName.toLowerCase.startsWith("all")) AllDeletedFile else DeletedFile)
      case _ => None
    }
  }

  /** Unpacks the wanted entries of `zip` into `targetDir` and returns their names, sorted.
    *
    * The bytes are copied unchanged. A zip without one of the five tables, or with two entries for the same
    * file, is an error: nothing is silently skipped.
    */
  def extract(zip: Path, targetDir: Path): Either[String, Seq[String]] =
    Try {
      Using.resource(new ZipFile(zip.toFile)) { archive =>
        val wanted = archive
          .entries()
          .asScala
          .toSeq
          .filterNot(_.isDirectory)
          .flatMap(e => classify(e.getName).map(_ -> e))
        val repeated =
          wanted.groupBy(_._1).collect { case (name, entries) if entries.size > 1 => name }.toSeq.sorted
        val missing = Tables.map(t => s"$t.txt").filterNot(wanted.map(_._1).contains)

        if (repeated.nonEmpty) Left(s"${zip.getFileName}: more than one entry for ${repeated.mkString(", ")}")
        else if (missing.nonEmpty) Left(s"${zip.getFileName}: missing ${missing.mkString(", ")}")
        else {
          Files.createDirectories(targetDir)
          wanted.foreach { case (name, entry) =>
            Using.resource(archive.getInputStream(entry)) { in =>
              Files.copy(in, targetDir.resolve(name), StandardCopyOption.REPLACE_EXISTING)
            }
          }
          Right(wanted.map(_._1).sorted)
        }
      }
    }.toEither.left.map(e => s"${zip.getFileName}: cannot unpack (${e.getMessage})").flatMap(identity)
}
