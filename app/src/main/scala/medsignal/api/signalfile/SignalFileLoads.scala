package medsignal.api.signalfile

import java.sql.{Connection, Timestamp}
import java.time.LocalDateTime

import scala.util.Using

import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import medsignal.api.Database

/** When a signals file was last loaded, and when that file was made. */
final case class LastLoad(loadedAt: LocalDateTime, madeAt: LocalDateTime)

/** The `signal_file_load` table: one row per file loaded. It only grows. */
object SignalFileLoads:

  val Table = "signal_file_load"

  /** `publish_state` belongs to the pipeline's publish job, which creates it in the same words. */
  val ddl: List[String] = List(
    s"""CREATE TABLE IF NOT EXISTS $Table (
          loaded_at TIMESTAMP NOT NULL, file_name VARCHAR NOT NULL, sha256 VARCHAR NOT NULL,
          made_at TIMESTAMP NOT NULL, published_at TIMESTAMP NOT NULL, newest_quarter VARCHAR,
          drugs BIGINT NOT NULL, signals BIGINT NOT NULL)""",
    """CREATE TABLE IF NOT EXISTS publish_state (
          table_name VARCHAR PRIMARY KEY, row_count BIGINT NOT NULL, fingerprint VARCHAR NOT NULL,
          published_at TIMESTAMP NOT NULL)"""
  )

  /** Only the record of loads: an installation without signals has no `publish_state`. */
  val ensureTable: ConnectionIO[Unit] = Fragment.const(ddl.head).update.run.void

  val last: ConnectionIO[Option[LastLoad]] =
    Database.tablesExist(Table).flatMap {
      case false => Option.empty[LastLoad].pure[ConnectionIO]
      case true  =>
        sql"SELECT loaded_at, made_at FROM signal_file_load ORDER BY loaded_at DESC LIMIT 1"
          .query[LastLoad]
          .option
    }

  /** In the transaction of the load. */
  private[signalfile] def record(
      connection: Connection,
      source: LoadSignals.Source,
      manifest: Manifest,
      now: LocalDateTime
  ): Unit =
    Using.resource(connection.prepareStatement(s"INSERT INTO $Table VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) { s =>
      s.setTimestamp(1, Timestamp.valueOf(now))
      s.setString(2, source.name.take(300))
      s.setString(3, source.sha256)
      s.setTimestamp(4, SignalFile.time(manifest.createdAt))
      s.setTimestamp(5, SignalFile.time(manifest.publishedAt))
      s.setString(6, manifest.newestQuarter.orNull)
      s.setLong(7, manifest.drugs)
      s.setLong(8, manifest.signals)
      s.executeUpdate()
    }
    ()
