package medsignal.publish

import java.sql.{Connection, DriverManager}
import java.util.Properties

import scala.util.Using

import com.typesafe.config.Config

/** The database the application reads: PostgreSQL in deployment, an H2 file otherwise.
  *
  * The password is kept out of `toString`, so it cannot reach a log line by accident.
  */
final case class ServingDb(url: String, user: String, password: String) {

  def driver: String = ServingDb.driverFor(url)

  def connect(): Connection = {
    Class.forName(driver)
    DriverManager.getConnection(url, user, password)
  }

  /** What Spark's JDBC writer needs besides the URL. */
  def properties: Properties = {
    val properties = new Properties()
    properties.setProperty("user", user)
    properties.setProperty("password", password)
    properties.setProperty("driver", driver)
    properties
  }

  override def toString: String = s"ServingDb($url, $user, ***)"
}

object ServingDb {

  /** Used when `medsignal.serving.url` is not set. The same file the application opens by default. */
  val DefaultUrl: String =
    "jdbc:h2:file:./data/serving/medsignal;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE"

  /** The H2 settings this job relies on. `AUTO_SERVER` only applies to a database in a file. */
  private val H2Settings: Seq[(String, String)] = Seq("MODE" -> "PostgreSQL", "DATABASE_TO_LOWER" -> "TRUE")
  private val H2FileSettings: Seq[(String, String)] = Seq("AUTO_SERVER" -> "TRUE")

  /** Reads `medsignal.serving.url`, `.user` and `.password`. */
  def load(config: Config): ServingDb = {
    def setting(key: String, default: String): String =
      if (config.hasPath(key)) config.getString(key) else default
    ServingDb(
      withH2Settings(setting("medsignal.serving.url", DefaultUrl)),
      setting("medsignal.serving.user", "sa"),
      setting("medsignal.serving.password", "")
    )
  }

  /** Adds to an H2 URL the settings it does not name itself: PostgreSQL mode and lower-case names, so the
    * same statements run on both databases, and for a file `AUTO_SERVER`, so this job can open the file while
    * the application holds it open. Any other URL is returned as it is.
    */
  def withH2Settings(url: String): String =
    if (!url.startsWith("jdbc:h2:")) url
    else {
      val named = url.split(';').drop(1).map(_.takeWhile(_ != '=').trim.toUpperCase).toSet
      val wanted = if (url.startsWith("jdbc:h2:file:")) H2Settings ++ H2FileSettings else H2Settings
      wanted.filterNot { case (name, _) => named(name) }.foldLeft(url) { case (soFar, (name, value)) =>
        s"$soFar;$name=$value"
      }
    }

  def driverFor(url: String): String =
    if (url.startsWith("jdbc:postgresql:")) "org.postgresql.Driver" else "org.h2.Driver"

  /** A name in double quotes, which both databases read as written. Needed for a column such as `check`. */
  def quoted(name: String): String = "\"" + name + "\""

  /** Runs one statement and returns the number of rows it changed. */
  def execute(connection: Connection, sql: String): Int =
    Using.resource(connection.createStatement())(_.executeUpdate(sql))

  def count(connection: Connection, table: String): Long =
    Using.resource(connection.createStatement()) { statement =>
      Using.resource(statement.executeQuery(s"SELECT COUNT(*) FROM $table")) { rows =>
        rows.next()
        rows.getLong(1)
      }
    }

  /** The names of every table, in lower case. */
  def tables(connection: Connection): Set[String] =
    Using.resource(connection.createStatement()) { statement =>
      Using.resource(statement.executeQuery("SELECT LOWER(table_name) FROM information_schema.tables")) {
        rows => Iterator.continually(rows).takeWhile(_.next()).map(_.getString(1)).toSet
      }
    }
}
