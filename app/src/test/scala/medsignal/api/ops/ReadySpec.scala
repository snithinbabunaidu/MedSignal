package medsignal.api.ops

import java.util.UUID

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.*
import doobie.implicits.*
import io.circe.parser.parse
import medsignal.api.{AppConfig, Database, Routes}
import org.http4s.*
import org.http4s.implicits.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ReadySpec extends AnyFlatSpec with should.Matchers:

  private def memory(): Transactor[IO] =
    val url = s"jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    Database.transactor(AppConfig(url, "sa", "", 0))

  private def ready(xa: Transactor[IO], expected: List[String]): (Status, String) =
    val response = Ready.routes(xa, expected).orNotFound.run(Request[IO](Method.GET, uri"/api/ready"))
    response.flatMap(r => r.as[String].map(r.status -> _)).unsafeRunSync()

  behavior of "GET /api/ready"

  it should "answer 200 when the tables of a started app are there" in {
    val xa = memory()
    Routes.ensureTables.transact(xa).unsafeRunSync()
    val expected = Ready.expectedTables.transact(xa).unsafeRunSync()
    expected should contain allElementsOf Ready.core
    val (status, body) = ready(xa, expected)
    status shouldBe Status.Ok
    parse(body) shouldBe parse("""{"status":"ready"}""")
  }

  it should "answer 503 without names when a table is missing" in {
    val (status, body) = ready(memory(), Ready.core)
    status shouldBe Status.ServiceUnavailable
    parse(body) shouldBe parse("""{"status":"not ready"}""")
  }

  it should "notice a table that disappears after the start" in {
    val xa = memory()
    Routes.ensureTables.transact(xa).unsafeRunSync()
    sql"CREATE TABLE extra (a INT)".update.run.transact(xa).unsafeRunSync()
    val expected = Ready.expectedTables.transact(xa).unsafeRunSync()
    sql"DROP TABLE extra".update.run.transact(xa).unsafeRunSync()
    ready(xa, expected)._1 shouldBe Status.ServiceUnavailable
  }

  it should "answer 503 without details when the database cannot be reached" in {
    val xa = Database.transactor(AppConfig("jdbc:h2:tcp://127.0.0.1:1/none", "sa", "", 0))
    val (status, body) = ready(xa, Ready.core)
    status shouldBe Status.ServiceUnavailable
    parse(body) shouldBe parse("""{"status":"not ready"}""")
  }
