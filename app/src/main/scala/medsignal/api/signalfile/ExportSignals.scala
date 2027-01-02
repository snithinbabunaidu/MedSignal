package medsignal.api.signalfile

import java.io.{BufferedWriter, OutputStreamWriter}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.security.DigestOutputStream
import java.sql.{Connection, DriverManager, Timestamp}
import java.time.{LocalDateTime, ZoneOffset}
import java.util.zip.{ZipEntry, ZipOutputStream}

import scala.util.Using

import io.circe.syntax.*
import medsignal.api.{AppConfig, Database}

/** Writes the published signals into one file that `LoadSignals` reads on a hospital's server. It reads the
  * serving database and changes nothing in it.
  *
  * {{{
  * sbt "app/runMain medsignal.api.signalfile.ExportSignals [file.zip]"
  * }}}
  */
object ExportSignals:

  private val FetchSize = 5000

  /** Everything is read in one transaction, so that a publish meanwhile cannot mix two states. */
  def write(connection: Connection, file: Path, now: LocalDateTime): Manifest =
    import SignalFile.*
    if Files.exists(file) then stop(s"$file exists already; give another name")
    connection.setAutoCommit(false)
    connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
    val found = SignalFile.tables(connection)
    val missing = SignalTables.all.filter(t => t.needed && !found.contains(t.name)).map(_.name)
    if missing.nonEmpty then
      stop(
        s"this database has no published signals: ${missing.mkString(", ")} missing. Run the pipeline first"
      )
    val present = SignalTables.all.filter(t => found.contains(t.name))
    val different = present.flatMap(t => differences(t, found(t.name)))
    if different.nonEmpty then
      stop(s"the published tables are of another version of MedSignal: ${different.mkString("; ")}")
    def rows(table: String) = one(connection, s"SELECT COUNT(*) FROM $table")(_.getLong(1))
    val (drugs, signals) = (rows("drug"), rows("signal"))
    if drugs == 0 || signals == 0 then stop("this database holds no signals. Run the pipeline first")

    val names = present.map(t => s"'${t.name}'").mkString(", ")
    def published(which: String): String =
      if !found.contains("publish_state") then now.toString
      else
        one(connection, s"SELECT MAX(published_at) FROM publish_state WHERE table_name IN ($which)")(r =>
          Option(r.getTimestamp(1)).fold(now)(_.toLocalDateTime).toString
        )

    Option(file.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
    val partial = file.resolveSibling(s"${file.getFileName}.partial")
    try
      val manifest = Using.resource(new ZipOutputStream(Files.newOutputStream(partial))) { zip =>
        val entries = present.map(writeTable(connection, zip, _))
        val manifest = Manifest(
          Format,
          Version,
          now.withNano(0).toString,
          published(names),
          published("'signal'"),
          one(connection, "SELECT MAX(quarter) FROM adverse_event_stat")(r => Option(r.getString(1))),
          drugs,
          signals,
          entries
        )
        zip.putNextEntry(new ZipEntry(ManifestName))
        zip.write(manifest.asJson.spaces2.getBytes(UTF_8))
        zip.closeEntry()
        manifest
      }
      Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE)
      manifest
    finally
      Files.deleteIfExists(partial)
      connection.rollback()

  private def writeTable(connection: Connection, zip: ZipOutputStream, table: SignalTable): FileTable =
    val digest = SignalFile.sha256
    zip.putNextEntry(new ZipEntry(SignalFile.entry(table.name)))
    val out = new BufferedWriter(new OutputStreamWriter(new DigestOutputStream(zip, digest), UTF_8), 1 << 16)
    val columns = table.columns.map(c => table.exported.get(c.name).fold(c.name)(e => s"$e AS ${c.name}"))
    val rows = Using.resource(connection.createStatement()) { statement =>
      statement.setFetchSize(FetchSize)
      Using.resource(statement.executeQuery(s"SELECT ${columns.mkString(", ")} FROM ${table.name}")) { row =>
        Iterator.continually(row).takeWhile(_.next()).foldLeft(0L) { (n, r) =>
          out.write(SignalFile.line(r, table.columns))
          out.write('\n')
          n + 1
        }
      }
    }
    out.flush()
    zip.closeEntry()
    FileTable(table.name, rows, SignalFile.hex(digest.digest()))

  def summary(file: Path, manifest: Manifest): List[String] =
    val labels = manifest.tables.find(_.name == "ai_label_read").fold(0L)(_.rows)
    List(
      s"Written: $file (${Files.size(file) / 1000000} MB)",
      f"${manifest.signals}%,d signals of ${manifest.drugs}%,d drugs, FDA reports through ${manifest.newestQuarter.getOrElse("an unknown quarter")}",
      if labels == 0 then "No AI reading is in it" else s"AI reading of $labels labels is in it",
      s"SHA-256: ${digestOf(file)}",
      "The reaction names are MedDRA terms, which are licensed. Do not publish this file or pass it on before",
      "you know that the licences of both sides allow it."
    )

  def digestOf(file: Path): String =
    val digest = SignalFile.sha256
    Using.resource(Files.newInputStream(file)) { in =>
      val buffer = new Array[Byte](1 << 16)
      Iterator.continually(in.read(buffer)).takeWhile(_ >= 0).foreach(digest.update(buffer, 0, _))
    }
    SignalFile.hex(digest.digest())

  private def run(args: List[String]): Unit =
    val now = LocalDateTime.now(ZoneOffset.UTC)
    val file = args match
      case Nil       => Paths.get("data", "signals", s"medsignal-signals-${now.toLocalDate}.zip")
      case List(one) => Paths.get(one)
      case _         => SignalFile.stop("usage: ExportSignals [file.zip]")
    val config = AppConfig.load()
    Class.forName(Database.driverFor(config.url))
    val manifest = Using.resource(DriverManager.getConnection(config.url, config.user, config.password))(
      write(_, file, now)
    )
    summary(file, manifest).foreach(println)

  /** `IArray` for the reason given at `ResetAdmin.main`. */
  def main(args: IArray[String]): Unit = Command.run("ExportSignals")(run(args.toList))
