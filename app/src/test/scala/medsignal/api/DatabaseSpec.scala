package medsignal.api

import java.nio.file.Files
import java.sql.DriverManager

import cats.effect.unsafe.implicits.global
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class DatabaseSpec extends AnyFlatSpec with should.Matchers:

  behavior of "Database.keepOpen"

  /** Sessions open on the database, counted from a connection of its own. */
  private def sessions(url: String): Int =
    val c = DriverManager.getConnection(url, "sa", "")
    try
      val rs = c.createStatement().executeQuery("SELECT COUNT(*) FROM information_schema.sessions")
      rs.next()
      rs.getInt(1) - 1
    finally c.close()

  it should "hold one connection to an H2 file database while in use, and close it after" in {
    val dir = Files.createTempDirectory("keepopen")
    val url = s"jdbc:h2:file:$dir/db;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
    Database
      .keepOpen(AppConfig(url, "sa", "", 0))
      .use(_ => cats.effect.IO(sessions(url)))
      .unsafeRunSync() shouldBe 1
    sessions(url) shouldBe 0
  }

  it should "open nothing for another database" in {
    val url = "jdbc:h2:mem:keepopen;DB_CLOSE_DELAY=-1"
    Database
      .keepOpen(AppConfig(url, "sa", "", 0))
      .use(_ => cats.effect.IO(sessions(url)))
      .unsafeRunSync() shouldBe 0
  }
