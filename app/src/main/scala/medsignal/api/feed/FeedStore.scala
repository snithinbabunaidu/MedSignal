package medsignal.api.feed

import java.sql.{Date, Timestamp}

import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import medsignal.api.site.WatchRoutes

/** The tables of the feed. `recall_notice` and `recall_code` are those of `publish.serving`. */
object FeedStore:

  val ensureTables: ConnectionIO[Unit] =
    List(
      sql"""CREATE TABLE IF NOT EXISTS recall_notice (
              recall_number VARCHAR PRIMARY KEY, rxcui VARCHAR, classification VARCHAR NOT NULL,
              status VARCHAR NOT NULL, reason VARCHAR, product_text VARCHAR, code_text VARCHAR, firm VARCHAR,
              report_date DATE NOT NULL, source_url VARCHAR, ndcs INT NOT NULL, lots INT NOT NULL,
              all_lots BOOLEAN NOT NULL, lot_range BOOLEAN NOT NULL)""",
      sql"""CREATE TABLE IF NOT EXISTS recall_code (
              recall_number VARCHAR NOT NULL, kind VARCHAR NOT NULL, code VARCHAR NOT NULL, product VARCHAR,
              field VARCHAR NOT NULL, found VARCHAR NOT NULL, found_at INT NOT NULL,
              PRIMARY KEY (recall_number, kind, code))""",
      sql"CREATE INDEX IF NOT EXISTS recall_code_product ON recall_code(product)",
      sql"CREATE INDEX IF NOT EXISTS recall_code_code ON recall_code(code)",
      // one row for each load of the whole data set that finished
      sql"CREATE TABLE IF NOT EXISTS recall_feed_load (loaded_at TIMESTAMP NOT NULL, recalls INT NOT NULL)",
      sql"""CREATE TABLE IF NOT EXISTS early_notice (
              link VARCHAR PRIMARY KEY, title VARCHAR NOT NULL, company VARCHAR, product VARCHAR,
              published_at TIMESTAMP NOT NULL, summary VARCHAR, first_seen_at TIMESTAMP NOT NULL)"""
    ).traverse_(_.update.run)

  enum Change:
    case Added, Changed, Unchanged

  private type Row = (
      Option[String],
      String,
      String,
      Option[String],
      Option[String],
      Option[String],
      Option[String],
      Date,
      Option[String],
      (Int, Int, Boolean, Boolean)
  )

  private def row(r: FeedRecall, rxcui: Option[String]): Row =
    (
      rxcui,
      r.classification,
      r.status,
      Some(r.reason),
      Some(r.productText),
      Some(r.codeText),
      Some(r.firm),
      Date.valueOf(r.reportDate),
      Some(r.sourceUrl),
      (r.ndcs, r.lots, r.allLots, r.lotRange)
    )

  /** Writes one recall and its codes together. An `rxcui` already stored is kept when the new one is empty.
    * The caller commits, so that a reader never sees half a recall.
    */
  def upsert(r: FeedRecall): ConnectionIO[Change] =
    for
      old <- sql"""SELECT rxcui, classification, status, reason, product_text, code_text, firm, report_date,
                     source_url, ndcs, lots, all_lots, lot_range
                   FROM recall_notice WHERE recall_number = ${r.number}""".query[Row].option
      oldCodes <- sql"""SELECT kind, code, product, field, found, found_at FROM recall_code
                        WHERE recall_number = ${r.number}""".query[FeedCode].to[List]
      rxcui = r.rxcui.orElse(old.flatMap(_._1))
      next = row(r, rxcui)
      change <-
        if old.contains(next) && oldCodes.toSet == r.codes.toSet then Change.Unchanged.pure[ConnectionIO]
        else write(r, rxcui).as(if old.isDefined then Change.Changed else Change.Added)
    yield change

  private def write(r: FeedRecall, rxcui: Option[String]): ConnectionIO[Unit] =
    val date = Date.valueOf(r.reportDate)
    sql"DELETE FROM recall_code WHERE recall_number = ${r.number}".update.run *>
      sql"DELETE FROM recall_notice WHERE recall_number = ${r.number}".update.run *>
      sql"""INSERT INTO recall_notice (recall_number, rxcui, classification, status, reason, product_text,
              code_text, firm, report_date, source_url, ndcs, lots, all_lots, lot_range)
            VALUES (${r.number}, $rxcui, ${r.classification}, ${r.status}, ${r.reason}, ${r.productText},
              ${r.codeText}, ${r.firm}, $date, ${r.sourceUrl}, ${r.ndcs}, ${r.lots}, ${r.allLots},
              ${r.lotRange})""".update.run *>
      Update[(String, FeedCode)](
        """INSERT INTO recall_code (recall_number, kind, code, product, field, found, found_at)
           VALUES (?, ?, ?, ?, ?, ?, ?)"""
      ).updateMany(r.codes.map(r.number -> _)).void

  /** One commit for each recall, on one connection. */
  def upsertEach(recalls: List[FeedRecall]): ConnectionIO[List[Change]] =
    recalls.traverse(r => upsert(r) <* FC.commit)

  val loaded: ConnectionIO[Boolean] =
    sql"SELECT COUNT(*) FROM recall_feed_load".query[Long].unique.map(_ > 0)

  def recordLoad(at: Timestamp, recalls: Int): ConnectionIO[Unit] =
    sql"INSERT INTO recall_feed_load (loaded_at, recalls) VALUES ($at, $recalls)".update.run.void

  val openNumbers: ConnectionIO[List[String]] =
    (fr"SELECT recall_number FROM recall_notice WHERE" ++ WatchRoutes.Open).query[String].to[List]
