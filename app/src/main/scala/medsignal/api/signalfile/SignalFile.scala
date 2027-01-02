package medsignal.api.signalfile

import java.io.{BufferedReader, InputStream, InputStreamReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.{DigestInputStream, MessageDigest}
import java.sql.{Connection, PreparedStatement, ResultSet, Timestamp, Types}

import scala.util.Using

import io.circe.Codec

/** One table in a signals file. `sha256` is of its entry as written. */
final case class FileTable(name: String, rows: Long, sha256: String) derives Codec.AsObject

/** What the file says of itself. Times are as the serving database stored them.
  *
  * @param publishedAt
  *   when the newest of its tables was published: what tells an older file from a newer one
  * @param newestQuarter
  *   the newest quarter of FDA reports, such as `2026Q2`
  */
final case class Manifest(
    format: String,
    version: Int,
    createdAt: String,
    publishedAt: String,
    signalsPublishedAt: String,
    newestQuarter: Option[String],
    drugs: Long,
    signals: Long,
    tables: List[FileTable]
) derives Codec.AsObject

/** A problem to tell the person who runs the command, in their words. */
final class SignalFileProblem(message: String) extends RuntimeException(message)

/** The signals file: a zip with one text entry per table and `manifest.json`. A row is one line, its values
  * parted by tabs, written as PostgreSQL's text format writes them: `\N` is null, and a backslash, tab or
  * line end inside a value is escaped.
  */
object SignalFile:

  val Format = "medsignal-signals"
  val Version = 1
  val ManifestName = "manifest.json"

  def entry(table: String): String = s"$table.tsv"

  def stop(message: String): Nothing = throw new SignalFileProblem(message)

  def hex(bytes: Array[Byte]): String = bytes.map(b => f"${b & 0xff}%02x").mkString

  def sha256: MessageDigest = MessageDigest.getInstance("SHA-256")

  // ---------- rows ----------

  private val Null = "\\N"

  def escaped(value: String): String =
    if !value.exists(c => c == '\\' || c == '\t' || c == '\n' || c == '\r') then value
    else
      value.flatMap {
        case '\\' => "\\\\"
        case '\t' => "\\t"
        case '\n' => "\\n"
        case '\r' => "\\r"
        case c    => c.toString
      }

  def unescaped(text: String): String =
    if text.indexOf('\\') < 0 then text
    else
      val out = new StringBuilder(text.length)
      var i = 0
      while i < text.length do
        val c = text.charAt(i)
        if c != '\\' then out.append(c)
        else
          i += 1
          if i == text.length then stop("a value ends in the middle of an escape")
          out.append(text.charAt(i) match
            case 't'  => '\t'
            case 'n'  => '\n'
            case 'r'  => '\r'
            case '\\' => '\\'
            case _    => stop("a value holds an unknown escape"))
        i += 1
      out.toString

  def line(row: ResultSet, columns: List[Column]): String =
    columns.zipWithIndex
      .map { (column, at) =>
        val i = at + 1
        val value = column.kind match
          case Kind.Text   => Option(row.getString(i)).map(escaped)
          case Kind.Whole  => Some(row.getInt(i).toString)
          case Kind.Big    => Some(row.getLong(i).toString)
          case Kind.Number => Some(row.getDouble(i).toString)
          case Kind.Flag   => Some(row.getBoolean(i).toString)
          case Kind.Time   => Option(row.getTimestamp(i)).map(_.toLocalDateTime.toString)
        value.filterNot(_ => row.wasNull).getOrElse(Null)
      }
      .mkString("\t")

  def bind(statement: PreparedStatement, columns: List[Column], line: String): Unit =
    val values = line.split("\t", -1)
    if values.length != columns.length then
      stop(s"a row has ${values.length} values and not ${columns.length}")
    columns.iterator.zip(values.iterator).zipWithIndex.foreach { case ((column, text), at) =>
      val i = at + 1
      if text == Null then
        statement.setNull(
          i,
          column.kind match
            case Kind.Text   => Types.VARCHAR
            case Kind.Whole  => Types.INTEGER
            case Kind.Big    => Types.BIGINT
            case Kind.Number => Types.DOUBLE
            case Kind.Flag   => Types.BOOLEAN
            case Kind.Time   => Types.TIMESTAMP
        )
      else
        column.kind match
          case Kind.Text   => statement.setString(i, unescaped(text))
          case Kind.Whole  => statement.setInt(i, text.toInt)
          case Kind.Big    => statement.setLong(i, text.toLong)
          case Kind.Number => statement.setDouble(i, text.toDouble)
          case Kind.Flag   => statement.setBoolean(i, text.toBoolean)
          case Kind.Time   => statement.setTimestamp(i, time(text))
    }

  def time(text: String): Timestamp = Timestamp.valueOf(java.time.LocalDateTime.parse(text))

  /** Reads every line, and gives how many there were and the SHA-256 of all bytes. */
  def lines(in: InputStream)(each: String => Unit): (Long, String) =
    val digest = sha256
    val reader = new BufferedReader(new InputStreamReader(new DigestInputStream(in, digest), UTF_8), 1 << 16)
    val rows = Iterator.continually(reader.readLine()).takeWhile(_ != null).foldLeft(0L) { (n, text) =>
      each(text)
      n + 1
    }
    (rows, hex(digest.digest()))

  // ---------- database ----------

  def execute(connection: Connection, sql: String): Int =
    Using.resource(connection.createStatement())(_.executeUpdate(sql))

  def one[A](connection: Connection, sql: String)(read: ResultSet => A): A =
    Using.resource(connection.createStatement()) { statement =>
      Using.resource(statement.executeQuery(sql)) { row =>
        row.next()
        read(row)
      }
    }

  /** The column names of each table, in lower case. */
  def tables(connection: Connection): Map[String, Set[String]] =
    Using
      .resource(connection.createStatement()) { statement =>
        Using.resource(
          statement.executeQuery(
            """SELECT LOWER(table_name), LOWER(column_name) FROM information_schema.columns
            WHERE LOWER(table_schema) = LOWER(CURRENT_SCHEMA)"""
          )
        ) { rows =>
          Iterator.continually(rows).takeWhile(_.next()).map(r => r.getString(1) -> r.getString(2)).toList
        }
      }
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.toSet)
      .toMap

  /** What differs between a table that exists and the one this version expects. */
  def differences(table: SignalTable, found: Set[String]): List[String] =
    val expected = table.columns.map(_.name).toSet
    (expected -- found).toList.sorted.map(c => s"${table.name}.$c is missing") ++
      (found -- expected).toList.sorted.map(c => s"${table.name}.$c is not known")
