package medsignal.publish

import java.sql.Connection

import scala.util.Using
import scala.util.control.NonFatal

import medsignal.common.{Cadence, RunContext, Settings, Stage, StageResult}
import org.apache.spark.sql.{DataFrame, SaveMode}
import org.apache.spark.sql.functions.{col, count, lit, sum, xxhash64}
import org.apache.spark.sql.types.DecimalType
import org.slf4j.LoggerFactory

/** The rows of one table: how many there are, and a number computed from every value of every row. Two sets
  * of rows with the same fingerprint are taken to be the same rows.
  */
final case class Fingerprint(rows: Long, sum: String)

/** What one table held: the rows in scope in the result tables, and the rows in the serving table after the
  * publish. `replaced` is false when the rows had not changed since the last publish and the table was left
  * as it was.
  */
final case class TableCount(table: String, scoped: Long, serving: Long, replaced: Boolean)

/** Copies the result tables the application shows into the serving database, replacing every table whose rows
  * changed in one transaction.
  *
  * For each publisher Spark computes the fingerprint of its rows. A table whose fingerprint equals the one
  * recorded at the last publish is left alone. For the others Spark fills a staging table; then one
  * connection deletes and refills each serving table from its staging table, records the new fingerprints,
  * and commits once. A reader keeps seeing the previous rows until that commit, and a failure before it
  * leaves every serving table as it was. The stage only touches the tables of its publishers and its own
  * `publish_state`; `triage_event` belongs to the application.
  *
  * @param beforeCommit
  *   runs after every table is refilled and before the commit; tests use it to read from a second connection
  */
final class PublishStage(
    publishers: () => Either[String, Seq[Publisher]],
    database: () => ServingDb,
    beforeCommit: () => Unit
) extends Stage {

  def this() = this(() => PublisherRegistry.load(), () => ServingDb.load(Settings.config), () => ())

  import PublishStage._

  val name: String = Name

  val cadences: Set[Cadence] = Cadence.all.toSet

  def run(ctx: RunContext): StageResult = {
    val found = publishers().fold(message => throw new IllegalStateException(s"$Name: $message"), identity)
    if (found.isEmpty) throw new IllegalStateException(s"$Name: no publisher is registered")
    val db = database()
    log.info(s"$Name: publishing ${found.length} tables to $db")
    val counts = publish(ctx, db, found, beforeCommit)
    counts.foreach { c =>
      val what = if (c.replaced) "replaced" else "unchanged, left as it was"
      log.info(s"$Name: ${c.table}: ${c.scoped} rows in scope, ${c.serving} rows served ($what)")
    }
    StageResult(counts.map(_.scoped).sum, counts.map(_.serving).sum, 0L)
  }
}

object PublishStage {

  val Name: String = "publish.serving"

  /** One row per published table: the fingerprint of the rows it was last filled with. */
  val StateTable: String = "publish_state"

  private val StateDdl: String =
    s"""CREATE TABLE IF NOT EXISTS $StateTable (
       |  table_name VARCHAR PRIMARY KEY, row_count BIGINT NOT NULL, fingerprint VARCHAR NOT NULL,
       |  published_at TIMESTAMP NOT NULL)""".stripMargin

  private val log = LoggerFactory.getLogger(classOf[PublishStage])

  /** A publisher's rows, staged when they differ from what the table holds. */
  private final case class Staged(publisher: Publisher, print: Fingerprint, replaced: Boolean)

  def staging(table: String): String = s"stg_$table"

  /** `medsignal.publish.skipUnchanged`: leave a table alone when its rows did not change. */
  def skipUnchanged: Boolean = {
    val key = "medsignal.publish.skipUnchanged"
    val config = Settings.config
    !config.hasPath(key) || config.getBoolean(key)
  }

  /** Stages, swaps and verifies. The staging tables are dropped whether or not the publish succeeds. */
  def publish(
      ctx: RunContext,
      db: ServingDb,
      publishers: Seq[Publisher],
      beforeCommit: () => Unit
  ): Seq[TableCount] = {
    val recorded = prepare(db, publishers)
    val published = if (skipUnchanged) recorded else Map.empty[String, Fingerprint]
    try {
      val staged = publishers.map(p => stage(ctx, db, p, published.get(p.table)))
      swap(db, staged.filter(_.replaced), beforeCommit)
      verified(db, staged)
    } finally dropStaging(db, publishers)
  }

  /** The fingerprint of `rows`. It does not depend on the order of the rows. An empty column changes it, so a
    * value that moves from one column to the next is noticed.
    */
  def fingerprint(rows: DataFrame): Fingerprint = {
    val values = rows.columns.toSeq.flatMap(c => Seq(col(c).isNull, col(c)))
    val row = rows.agg(count(lit(1)), sum(xxhash64(values: _*).cast(DecimalType(38, 0)))).head()
    Fingerprint(row.getLong(0), if (row.isNullAt(1)) "0" else row.getDecimal(1).toPlainString)
  }

  /** Creates the tables that are not there yet and returns, per table, the fingerprint recorded at the last
    * publish. A table whose row count no longer matches its record is left out, so it is filled again.
    */
  private def prepare(db: ServingDb, publishers: Seq[Publisher]): Map[String, Fingerprint] =
    Using.resource(db.connect()) { connection =>
      publishers.foreach(_.ddl.foreach(ServingDb.execute(connection, _)))
      ServingDb.execute(connection, StateDdl)
      val tables = publishers.map(_.table).toSet
      recorded(connection).filter { case (table, print) =>
        tables(table) && ServingDb.count(connection, table) == print.rows
      }
    }

  private def recorded(connection: Connection): Map[String, Fingerprint] =
    Using.resource(connection.createStatement()) { statement =>
      Using.resource(statement.executeQuery(s"SELECT table_name, row_count, fingerprint FROM $StateTable")) {
        rows =>
          Iterator
            .continually(rows)
            .takeWhile(_.next())
            .map(r => r.getString(1) -> Fingerprint(r.getLong(2), r.getString(3)))
            .toMap
      }
    }

  /** Computes the fingerprint of the publisher's rows and, unless it is the one already published, has Spark
    * write the rows to an empty staging table with the columns of the serving table and no keys.
    *
    * With `sortedBy`, one connection writes the rows in that order, and the serving table is later filled in
    * the same order: rows that are read together are then stored together. Without it, several connections
    * write at once.
    */
  private def stage(
      ctx: RunContext,
      db: ServingDb,
      publisher: Publisher,
      published: Option[Fingerprint]
  ): Staged = {
    val rows = publisher.frame(ctx).select(publisher.columns.map(col): _*).persist()
    try {
      val print = fingerprint(rows)
      if (published.contains(print)) Staged(publisher, print, replaced = false)
      else {
        val target = staging(publisher.table)
        Using.resource(db.connect()) { connection =>
          ServingDb.execute(connection, s"DROP TABLE IF EXISTS $target")
          ServingDb.execute(
            connection,
            s"CREATE TABLE $target AS SELECT * FROM ${publisher.table} WHERE 1 = 0"
          )
        }
        val ordered =
          if (publisher.sortedBy.isEmpty) rows.coalesce(Settings.int("medsignal.publish.writers", 4))
          else rows.repartition(1).sortWithinPartitions(publisher.sortedBy.map(col): _*)
        ordered.write
          .mode(SaveMode.Append)
          .option("batchsize", Settings.int("medsignal.publish.batchSize", 5000).toLong)
          .jdbc(db.url, target, db.properties)
        Staged(publisher, print, replaced = true)
      }
    } finally {
      rows.unpersist()
      ()
    }
  }

  /** Row changes only: they are transactional on both databases, and a reader is not blocked by them. */
  private def swap(db: ServingDb, changed: Seq[Staged], beforeCommit: () => Unit): Unit =
    Using.resource(db.connect()) { connection =>
      connection.setAutoCommit(false)
      try {
        changed.foreach { s =>
          val table = s.publisher.table
          val columns = s.publisher.columns.map(ServingDb.quoted).mkString(", ")
          ServingDb.execute(connection, s"DELETE FROM $table")
          ServingDb.execute(
            connection,
            s"INSERT INTO $table ($columns) SELECT $columns FROM ${staging(table)}"
          )
          record(connection, table, s.print)
        }
        beforeCommit()
        connection.commit()
      } catch {
        case NonFatal(e) =>
          connection.rollback()
          throw e
      }
    }

  /** Part of the same transaction as the rows, so the record and the table cannot disagree. */
  private def record(connection: Connection, table: String, print: Fingerprint): Unit = {
    Using.resource(connection.prepareStatement(s"DELETE FROM $StateTable WHERE table_name = ?")) { delete =>
      delete.setString(1, table)
      delete.executeUpdate()
    }
    Using.resource(
      connection.prepareStatement(
        s"INSERT INTO $StateTable (table_name, row_count, fingerprint, published_at) " +
          "VALUES (?, ?, ?, CURRENT_TIMESTAMP)"
      )
    ) { insert =>
      insert.setString(1, table)
      insert.setLong(2, print.rows)
      insert.setString(3, print.sum)
      insert.executeUpdate()
    }
    ()
  }

  /** Every serving table must hold exactly the rows that were in scope. */
  private def verified(db: ServingDb, staged: Seq[Staged]): Seq[TableCount] = {
    val counts = Using.resource(db.connect()) { connection =>
      staged.map { s =>
        val table = s.publisher.table
        TableCount(table, s.print.rows, ServingDb.count(connection, table), s.replaced)
      }
    }
    val wrong = counts.filter(c => c.scoped != c.serving)
    if (wrong.nonEmpty)
      throw new IllegalStateException(
        s"$Name: serving tables differ from the rows in scope: " +
          wrong.map(c => s"${c.table} has ${c.serving}, expected ${c.scoped}").mkString("; ")
      )
    counts
  }

  private def dropStaging(db: ServingDb, publishers: Seq[Publisher]): Unit =
    Using.resource(db.connect()) { connection =>
      publishers.foreach(p => ServingDb.execute(connection, s"DROP TABLE IF EXISTS ${staging(p.table)}"))
    }
}
