package medsignal.api.purchases

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.{LocalDate, LocalDateTime}
import java.util.UUID

import cats.data.NonEmptyList
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.Codec

/** One accepted purchase file. `added` lines are new; `duplicates` were already in the history. */
final case class PurchaseUpload(
    uploadId: String,
    fileName: String,
    user: String,
    uploadedAt: String,
    lines: Int,
    added: Int,
    duplicates: Int,
    ignoredColumns: String
) derives Codec.AsObject

/** The purchase history as it stands. Lines dated before `cutoff` are kept but raise no match. */
final case class PurchaseSummary(
    lines: Int,
    recentLines: Int,
    oldLines: Int,
    undatedLines: Int,
    earliest: Option[LocalDate],
    latest: Option[LocalDate],
    cutoff: LocalDate,
    months: Int,
    uploads: List[PurchaseUpload]
) derives Codec.AsObject

/** The tables `purchase` and `purchase_upload`. They only grow. */
object PurchaseStore:

  /** How long a purchase raises matches. */
  val months: Int =
    sys.env.get("MEDSIGNAL_PURCHASE_MONTHS").flatMap(_.trim.toIntOption).filter(_ > 0).getOrElse(24)

  val ensureTables: ConnectionIO[Unit] =
    List(
      sql"""CREATE TABLE IF NOT EXISTS purchase_upload (
              upload_id VARCHAR PRIMARY KEY, file_name VARCHAR NOT NULL, user_name VARCHAR NOT NULL,
              uploaded_at TIMESTAMP NOT NULL, line_count INT NOT NULL, added INT NOT NULL,
              duplicates INT NOT NULL, ignored_columns VARCHAR NOT NULL)""",
      sql"""CREATE TABLE IF NOT EXISTS purchase (
              line_key VARCHAR PRIMARY KEY, upload_id VARCHAR NOT NULL, line_no INT NOT NULL,
              ndc VARCHAR, name VARCHAR, lot VARCHAR, purchased_on DATE, quantity DECIMAL(18, 3),
              supplier VARCHAR, invoice VARCHAR)""",
      sql"CREATE INDEX IF NOT EXISTS purchase_date ON purchase(purchased_on)"
    ).traverse_(_.update.run)

  private def hash(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)).map(b => f"${b & 0xff}%02x").mkString

  private def content(r: PurchaseRow): String =
    List(
      r.ndc.getOrElse(""),
      r.name.fold("")(_.toLowerCase),
      r.lot.fold("")(_.toUpperCase),
      r.purchasedOn.fold("")(_.toString),
      r.quantity.fold("")(_.bigDecimal.stripTrailingZeros.toPlainString),
      r.supplier.fold("")(_.toLowerCase),
      r.invoice.fold("")(_.toLowerCase)
    ).mkString("\u001f")

  /** Each row with what it is known by. Two equal lines of one file are two purchases; the same line in a
    * later file is the one already kept.
    */
  def keyed(rows: Vector[PurchaseRow]): Vector[(String, PurchaseRow)] =
    rows
      .foldLeft((Map.empty[String, Int], Vector.empty[(String, PurchaseRow)])) { case ((seen, out), row) =>
        val text = content(row)
        val n = seen.getOrElse(text, 0) + 1
        (seen.updated(text, n), out :+ (s"${hash(text)}-$n" -> row))
      }
      ._2

  def existing(keys: Vector[String]): ConnectionIO[Set[String]] =
    keys
      .grouped(1000)
      .toList
      .flatTraverse { batch =>
        NonEmptyList.fromList(batch.toList).fold(List.empty[String].pure[ConnectionIO]) { some =>
          (fr"SELECT line_key FROM purchase WHERE" ++ Fragments.in(fr"line_key", some))
            .query[String]
            .to[List]
        }
      }
      .map(_.toSet)

  private type Line = (
      String,
      String,
      Int,
      Option[String],
      Option[String],
      Option[String],
      Option[LocalDate],
      Option[BigDecimal],
      Option[String],
      Option[String]
  )

  def store(
      rows: Vector[PurchaseRow],
      fileName: String,
      user: String,
      ignored: List[String],
      at: LocalDateTime
  ): ConnectionIO[PurchaseUpload] =
    val id = UUID.randomUUID().toString
    val all = keyed(rows)
    for
      known <- existing(all.map(_._1))
      fresh = all.filterNot((key, _) => known(key))
      _ <- Update[Line](
        """INSERT INTO purchase (line_key, upload_id, line_no, ndc, name, lot, purchased_on, quantity,
             supplier, invoice) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"""
      ).updateMany(
        fresh.map((key, r) =>
          (key, id, r.line, r.ndc, r.name, r.lot, r.purchasedOn, r.quantity, r.supplier, r.invoice)
        )
      )
      upload = PurchaseUpload(
        id,
        fileName,
        user,
        at.toString,
        rows.size,
        fresh.size,
        rows.size - fresh.size,
        ignored.mkString(", ")
      )
      stamp = Timestamp.valueOf(at)
      _ <- sql"""INSERT INTO purchase_upload (upload_id, file_name, user_name, uploaded_at, line_count, added,
                   duplicates, ignored_columns)
                 VALUES ($id, $fileName, $user, $stamp, ${upload.lines}, ${upload.added},
                         ${upload.duplicates}, ${upload.ignoredColumns})""".update.run
    yield upload

  private val uploads: ConnectionIO[List[PurchaseUpload]] =
    sql"""SELECT upload_id, file_name, user_name, uploaded_at, line_count, added, duplicates, ignored_columns
          FROM purchase_upload ORDER BY uploaded_at DESC LIMIT 20"""
      .query[(String, String, String, Timestamp, Int, Int, Int, String)]
      .map((id, file, user, at, lines, added, dup, ignored) =>
        PurchaseUpload(id, file, user, at.toLocalDateTime.toString, lines, added, dup, ignored)
      )
      .to[List]

  def summary(today: LocalDate): ConnectionIO[PurchaseSummary] =
    val cutoff = today.minusMonths(months)
    (
      sql"""SELECT COUNT(*),
              COALESCE(SUM(CASE WHEN purchased_on < $cutoff THEN 1 ELSE 0 END), 0),
              COALESCE(SUM(CASE WHEN purchased_on IS NULL THEN 1 ELSE 0 END), 0),
              MIN(purchased_on), MAX(purchased_on) FROM purchase"""
        .query[(Int, Int, Int, Option[LocalDate], Option[LocalDate])]
        .unique,
      uploads
    ).mapN { case ((lines, old, undated, first, last), recent) =>
      PurchaseSummary(lines, lines - old, old, undated, first, last, cutoff, months, recent)
    }
