package medsignal.api

import java.sql.DriverManager

import scala.concurrent.duration.*

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import com.zaxxer.hikari.HikariConfig
import doobie.*
import doobie.hikari.HikariTransactor
import doobie.implicits.*

object Database:

  /** A connection of its own for every transaction: for tests and one-off tools. The app uses `pool`. */
  def transactor(config: AppConfig): Transactor[IO] =
    Transactor.fromDriverManager[IO](
      driver = driverFor(config.url),
      url = config.url,
      user = config.user,
      password = config.password,
      logHandler = None
    )

  val PoolSize: Int = 10

  /** How long a request waits for a free or new connection before it fails. */
  val ConnectionTimeout: FiniteDuration = 10.seconds

  /** The pool's settings. On PostgreSQL the socket also times out, so that a database that stops answering
    * cannot hold a connection for ever.
    */
  def poolSettings(config: AppConfig): HikariConfig =
    val settings = new HikariConfig()
    settings.setPoolName("medsignal")
    settings.setDriverClassName(driverFor(config.url))
    settings.setJdbcUrl(config.url)
    settings.setUsername(config.user)
    settings.setPassword(config.password)
    settings.setMaximumPoolSize(PoolSize)
    settings.setMinimumIdle(2)
    settings.setConnectionTimeout(ConnectionTimeout.toMillis)
    settings.setValidationTimeout(5.seconds.toMillis)
    settings.setIdleTimeout(10.minutes.toMillis)
    settings.setMaxLifetime(30.minutes.toMillis)
    if config.url.startsWith("jdbc:postgresql:") then
      settings.addDataSourceProperty("connectTimeout", "10")
      settings.addDataSourceProperty("socketTimeout", "120")
      settings.addDataSourceProperty("tcpKeepAlive", "true")
    settings

  /** A pool of connections, closed when the resource is released. */
  def pool(config: AppConfig): Resource[IO, Transactor[IO]] =
    Resource
      .eval(IO(poolSettings(config)))
      .flatMap(settings => HikariTransactor.fromHikariConfig[IO](settings, None))

  /** Holds one idle connection to an H2 file database while the app runs. Without a pool each request opens
    * its own connection, and H2 closes a database when its last connection closes, so without this a request
    * that arrives alone re-opens the whole file (about 300 ms on the full formulary, measured in A5). The
    * publish job still reaches the file through `AUTO_SERVER`. Other databases need nothing.
    */
  def keepOpen(config: AppConfig): Resource[IO, Unit] =
    if !config.url.startsWith("jdbc:h2:file:") then Resource.unit
    else
      Resource
        .make(IO.blocking {
          Class.forName(driverFor(config.url))
          DriverManager.getConnection(config.url, config.user, config.password)
        })(c => IO.blocking(c.close()))
        .void

  def driverFor(url: String): String =
    if url.startsWith("jdbc:postgresql:") then "org.postgresql.Driver" else "org.h2.Driver"

  /** The one table the app writes. */
  val ensureTriageTable: ConnectionIO[Int] =
    sql"""CREATE TABLE IF NOT EXISTS triage_event (
            event_id VARCHAR PRIMARY KEY, rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL,
            decision VARCHAR NOT NULL, note VARCHAR, user_name VARCHAR NOT NULL,
            decided_at TIMESTAMP NOT NULL)""".update.run *>
      // added after the table: why a signal was dismissed, and its cases when the decision was made
      sql"ALTER TABLE triage_event ADD COLUMN IF NOT EXISTS reason VARCHAR".update.run *>
      sql"ALTER TABLE triage_event ADD COLUMN IF NOT EXISTS cases BIGINT".update.run

  /** True when every named table exists. Names are compared without regard to case. */
  def tablesExist(names: String*): ConnectionIO[Boolean] =
    sql"SELECT LOWER(table_name) FROM information_schema.tables"
      .query[String]
      .to[Set]
      .map(found => names.forall(n => found.contains(n.toLowerCase)))
