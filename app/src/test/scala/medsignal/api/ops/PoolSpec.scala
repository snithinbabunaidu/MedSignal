package medsignal.api.ops

import java.nio.file.Files
import java.sql.DriverManager

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.implicits.*
import medsignal.api.{AppConfig, Database}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PoolSpec extends AnyFlatSpec with should.Matchers:

  behavior of "Database.pool"

  private def fileUrl(): String =
    val dir = Files.createTempDirectory("pool")
    s"jdbc:h2:file:$dir/db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE"

  private val sessions =
    sql"SELECT COUNT(*) FROM information_schema.sessions".query[Int].unique

  it should "serve more transactions at once than it has connections, on an H2 file" in {
    val config = AppConfig(fileUrl(), "sa", "", 0)
    val (answers, open) = Database
      .pool(config)
      .use(xa =>
        (1 to 50).toList.parTraverse(n => sql"SELECT $n".query[Int].unique.transact(xa)) product
          sessions.transact(xa)
      )
      .unsafeRunSync()
    answers shouldBe (1 to 50).toList
    open should (be >= 1 and be <= Database.PoolSize)
  }

  it should "close its connections when released" in {
    val url = fileUrl()
    Database
      .pool(AppConfig(url, "sa", "", 0))
      .use(sql"SELECT 1".query[Int].unique.transact(_))
      .unsafeRunSync()
    val c = DriverManager.getConnection(url, "sa", "")
    try
      val rs = c.createStatement().executeQuery("SELECT COUNT(*) FROM information_schema.sessions")
      rs.next()
      rs.getInt(1) shouldBe 1
    finally c.close()
  }

  it should "have a timeout, and socket timeouts only for PostgreSQL" in {
    val pg = Database.poolSettings(AppConfig("jdbc:postgresql://db:5432/medsignal", "u", "p", 0))
    pg.getConnectionTimeout shouldBe Database.ConnectionTimeout.toMillis
    pg.getDataSourceProperties.getProperty("socketTimeout") shouldBe "120"
    Database.poolSettings(AppConfig("jdbc:h2:mem:x", "sa", "", 0)).getDataSourceProperties shouldBe empty
  }
