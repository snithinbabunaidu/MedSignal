package medsignal.api

import cats.effect.IO
import doobie.*
import doobie.implicits.*

object Database:

  def transactor(config: AppConfig): Transactor[IO] =
    Transactor.fromDriverManager[IO](
      driver = driverFor(config.url),
      url = config.url,
      user = config.user,
      password = config.password,
      logHandler = None
    )

  def driverFor(url: String): String =
    if url.startsWith("jdbc:postgresql:") then "org.postgresql.Driver" else "org.h2.Driver"

  /** The one table the app writes. */
  val ensureTriageTable: ConnectionIO[Int] =
    sql"""CREATE TABLE IF NOT EXISTS triage_event (
            event_id VARCHAR PRIMARY KEY, rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL,
            decision VARCHAR NOT NULL, note VARCHAR, user_name VARCHAR NOT NULL,
            decided_at TIMESTAMP NOT NULL)""".update.run

  /** True when every named table exists. Names are compared without regard to case. */
  def tablesExist(names: String*): ConnectionIO[Boolean] =
    sql"SELECT LOWER(table_name) FROM information_schema.tables"
      .query[String]
      .to[Set]
      .map(found => names.forall(n => found.contains(n.toLowerCase)))
