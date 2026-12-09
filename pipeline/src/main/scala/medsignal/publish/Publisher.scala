package medsignal.publish

import medsignal.common.{Delta, RunContext}
import org.apache.spark.sql.{DataFrame, Dataset, Encoder, SparkSession}
import org.apache.spark.sql.functions.col
import org.slf4j.LoggerFactory

/** One table of the serving database: its definition, and the rows of the result tables that belong in it.
  *
  * A publisher is a class with a public no-argument constructor, registered by a file anywhere under the
  * classpath folder `medsignal/publish` that holds `class = "<its class name>"`. A task that adds a table
  * adds its own two files; nobody edits a central list.
  */
trait Publisher {

  /** The serving table, in lower case, for example `signal`. */
  def table: String

  /** `CREATE TABLE IF NOT EXISTS` and `CREATE INDEX IF NOT EXISTS` statements that run on both H2 and
    * PostgreSQL. They are run before every publish.
    */
  def ddl: Seq[String]

  /** The serving columns in the order of the table, in lower case. */
  def columns: Seq[String]

  /** The columns the rows are stored in order of, when the application reads rows with the same leading
    * values together (every signal of one drug, say). Empty when the order does not matter.
    */
  def sortedBy: Seq[String] = Nil

  /** Exactly `columns`, holding only the rows the application may show. */
  def frame(ctx: RunContext): DataFrame
}

object Publisher {

  private val log = LoggerFactory.getLogger(classOf[Publisher])

  /** A result table that a machine may not have built yet. Its serving table is then published empty, and the
    * log says so.
    */
  def optional[T: Encoder](path: String)(implicit spark: SparkSession): Dataset[T] = {
    if (!Delta.exists(path)) log.warn(s"publish: $path does not exist; its serving table will be empty")
    Delta.readOrEmpty[T](path)
  }

  /** Selects each `from` column under its serving name `to`, in the order given. */
  def renamed(rows: Dataset[_], names: Seq[(String, String)]): DataFrame =
    rows.select(names.map { case (from, to) => col(from).as(to) }: _*)
}
