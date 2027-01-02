package medsignal.api.signalfile

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.sql.{Connection, DriverManager, Timestamp}
import java.time.{LocalDateTime, ZoneOffset}
import java.util.zip.{ZipException, ZipFile}

import scala.util.Using
import scala.util.control.NonFatal

import io.circe.parser.decode
import medsignal.api.{AppConfig, Database}

/** Loads a signals file into the database of this installation. The whole file is checked before anything is
  * touched, and every table is then replaced in one transaction: a reader sees the previous signals until the
  * new ones are complete, and a failure leaves them as they were. Decisions, cases and uploads are in tables
  * of their own, which this never writes.
  */
object LoadSignals:

  private val BatchSize = 2000
  private val MaxManifest = 1000000

  /** `name` and `sha256` are of the file, for the record of loads. */
  final case class Source(path: Path, name: String, sha256: String)

  /** The manifest of a file whose every table has the rows and the checksum it says. */
  def check(path: Path): Manifest =
    import SignalFile.*
    try
      Using.resource(new ZipFile(path.toFile)) { zip =>
        val manifest = readManifest(zip)
        val known = SignalTables.all.map(_.name).toSet
        val names = manifest.tables.map(_.name)
        if names.distinct != names then stop("the file names a table twice")
        names.filterNot(known).foreach(n => stop(s"the file holds a table this version does not know: $n"))
        SignalTables.all
          .filter(t => t.needed && !names.contains(t.name))
          .foreach(t => stop(s"the file has no table ${t.name}"))
        manifest.tables.foreach { table =>
          val (rows, sha256) = tableLines(zip, table.name)(_ => ())
          if rows != table.rows || sha256 != table.sha256 then
            stop(s"the file is damaged: ${table.name} does not match its checksum")
        }
        if manifest.tables.exists(t => t.name == "signal" && t.rows == 0) then
          stop("the file holds no signals")
        manifest
      }
    catch case _: ZipException => stop("this is not a signals file, or it is damaged")

  private def readManifest(zip: ZipFile): Manifest =
    import SignalFile.*
    val entry = Option(zip.getEntry(ManifestName)).getOrElse(stop("this is not a signals file"))
    val text = Using.resource(zip.getInputStream(entry))(in => new String(in.readNBytes(MaxManifest), UTF_8))
    // the version is read first: a later version may have other fields
    val head = io.circe.parser.parse(text).toOption.map(_.hcursor)
    if !head.flatMap(_.get[String]("format").toOption).contains(Format) then
      stop("this is not a signals file")
    val version = head.flatMap(_.get[Int]("version").toOption).getOrElse(0)
    if version != Version then
      stop(s"the file has format version $version and this installation reads $Version; update MedSignal")
    decode[Manifest](text).getOrElse(stop("the file's description cannot be read"))

  private def tableLines(zip: ZipFile, table: String)(each: String => Unit): (Long, String) =
    val name = SignalFile.entry(table)
    val entry =
      Option(zip.getEntry(name)).getOrElse(SignalFile.stop(s"the file is damaged: $name is missing"))
    Using.resource(zip.getInputStream(entry))(SignalFile.lines(_)(each))

  /** Checks the file and puts it in the place of the signals this database holds.
    *
    * @param older
    *   allow a file published before the signals in use
    */
  def load(connection: Connection, source: Source, now: LocalDateTime, older: Boolean): Manifest =
    import SignalFile.*
    val manifest = check(source.path)
    connection.setAutoCommit(true)
    val before = SignalFile.tables(connection)
    val different =
      SignalTables.all.flatMap(t => before.get(t.name).toList.flatMap(differences(t, _)))
    if different.nonEmpty then
      stop(s"the tables of this database are of another version of MedSignal: ${different.mkString("; ")}")
    if before.contains("publish_state") && !older then
      val names = SignalTables.all.map(t => s"'${t.name}'").mkString(", ")
      val current =
        one(connection, s"SELECT MAX(published_at) FROM publish_state WHERE table_name IN ($names)")(r =>
          Option(r.getTimestamp(1))
        )
      current.filter(_.after(time(manifest.publishedAt))).foreach { at =>
        stop(
          s"the file is older (${manifest.publishedAt.take(10)}) than the signals in use (${at.toLocalDateTime.toLocalDate}). " +
            "Add --older to load it all the same"
        )
      }
    SignalTables.all.flatMap(_.ddl).foreach(execute(connection, _))
    SignalFileLoads.ddl.foreach(execute(connection, _))
    connection.setAutoCommit(false)
    try
      Using.resource(new ZipFile(source.path.toFile)) { zip =>
        SignalTables.all.foreach { table =>
          execute(connection, s"DELETE FROM ${table.name}")
          manifest.tables.find(_.name == table.name).foreach(fill(connection, zip, table, _))
          record(connection, table, manifest, source)
        }
      }
      SignalFileLoads.record(connection, source, manifest, now)
      connection.commit()
    catch
      case NonFatal(e) =>
        connection.rollback()
        throw e
    connection.setAutoCommit(true)
    // without this PostgreSQL plans the first queries as if the tables were empty
    if connection.getMetaData.getDatabaseProductName == "PostgreSQL" then
      SignalTables.all.foreach(t => execute(connection, s"ANALYZE ${t.name}"))
    manifest

  private def fill(connection: Connection, zip: ZipFile, table: SignalTable, expected: FileTable): Unit =
    val columns = table.columns.map(_.name)
    val insert =
      s"INSERT INTO ${table.name} (${columns.mkString(", ")}) VALUES (${columns.map(_ => "?").mkString(", ")})"
    Using.resource(connection.prepareStatement(insert)) { statement =>
      var waiting = 0
      val (rows, sha256) = tableLines(zip, table.name) { line =>
        try SignalFile.bind(statement, table.columns, line)
        catch
          case _: IllegalArgumentException | _: java.time.DateTimeException =>
            SignalFile.stop(s"the file holds a value of ${table.name} that cannot be read")
        statement.addBatch()
        waiting += 1
        if waiting == BatchSize then
          statement.executeBatch()
          waiting = 0
      }
      if waiting > 0 then statement.executeBatch()
      if rows != expected.rows || sha256 != expected.sha256 then
        SignalFile.stop("the file changed while it was read")
    }

  /** The record of publishes, by which the app knows that the signals changed. The fingerprint is no
    * fingerprint of the pipeline's, so a pipeline that publishes here later replaces the table.
    */
  private def record(connection: Connection, table: SignalTable, manifest: Manifest, source: Source): Unit =
    val rows = manifest.tables.find(_.name == table.name).fold(0L)(_.rows)
    Using.resource(connection.prepareStatement("DELETE FROM publish_state WHERE table_name = ?")) { s =>
      s.setString(1, table.name)
      s.executeUpdate()
    }
    Using.resource(
      connection.prepareStatement(
        "INSERT INTO publish_state (table_name, row_count, fingerprint, published_at) VALUES (?, ?, ?, ?)"
      )
    ) { s =>
      s.setString(1, table.name)
      s.setLong(2, rows)
      s.setString(3, s"file:${source.sha256}")
      s.setTimestamp(
        4,
        SignalFile.time(if table.name == "signal" then manifest.signalsPublishedAt else manifest.publishedAt)
      )
      s.executeUpdate()
    }
    ()

  /** PostgreSQL takes a batch as one statement with this, several times faster. */
  private[signalfile] def address(url: String): String =
    if !url.startsWith("jdbc:postgresql:") || url.contains("reWriteBatchedInserts") then url
    else s"$url${if url.contains("?") then "&" else "?"}reWriteBatchedInserts=true"

  private def run(args: List[String]): Unit =
    val (flags, files) = args.partition(_.startsWith("--"))
    if files.size != 1 || flags.exists(f => f != "--older" && !f.startsWith("--name=")) then
      SignalFile.stop("usage: LoadSignals <file.zip | -> [--older] [--name=<name to record>]")
    // "-" reads the file from standard input: the container cannot see the server's folders
    val copied = Option.when(files.head == "-")(Files.createTempFile("medsignal-signals", ".zip"))
    try
      copied.foreach(Files.copy(System.in, _, StandardCopyOption.REPLACE_EXISTING))
      val path = copied.getOrElse(Paths.get(files.head))
      if !Files.isRegularFile(path) then SignalFile.stop(s"no such file: $path")
      val named = flags.collectFirst { case s"--name=$n" if n.nonEmpty => n }
      val name = named.getOrElse(copied.fold(path.getFileName.toString)(_ => "standard input"))
      val source = Source(path, name, ExportSignals.digestOf(path))
      val config = AppConfig.load()
      Class.forName(Database.driverFor(config.url))
      val manifest =
        Using.resource(DriverManager.getConnection(address(config.url), config.user, config.password))(
          load(_, source, LocalDateTime.now(ZoneOffset.UTC), flags.contains("--older"))
        )
      println(
        f"Loaded: ${manifest.signals}%,d signals of ${manifest.drugs}%,d drugs, FDA reports through " +
          s"${manifest.newestQuarter.getOrElse("an unknown quarter")}"
      )
      println(s"SHA-256 of the file: ${source.sha256}")
    finally copied.foreach(Files.deleteIfExists(_))

  /** `IArray` for the reason given at `ResetAdmin.main`. */
  def main(args: IArray[String]): Unit = Command.run("LoadSignals")(run(args.toList))
