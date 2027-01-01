package medsignal.api

import java.nio.charset.StandardCharsets
import java.util.UUID

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.{Decoder, Json}
import io.circe.parser.parse
import org.http4s.*
import org.http4s.implicits.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** A fresh in-memory database per suite, with the A1 schema and the seed; routes are called in process. */
abstract class ApiSpecBase extends AnyFlatSpec with should.Matchers:

  private def resourceText(name: String): String =
    new String(getClass.getResourceAsStream(s"/A2/$name").readAllBytes(), StandardCharsets.UTF_8)

  val url: String =
    s"jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"

  val xa: Transactor[IO] = Database.transactor(AppConfig(url, "sa", "", 0))

  /** Runs every statement of a script, split on `;` at the end of a line. */
  def runScript(text: String): Unit =
    text
      .split(";\\s*\\n")
      .map(_.linesIterator.filterNot(_.trim.startsWith("--")).mkString("\n").trim)
      .filter(_.nonEmpty)
      .toList
      .traverse_(statement => Fragment.const(statement).update.run)
      .transact(xa)
      .unsafeRunSync()

  runScript(resourceText("schema.sql"))
  runScript(resourceText("seed.sql"))

  def app: HttpApp[IO] = Routes.api(xa).orNotFound

  def call(request: Request[IO]): (Status, Json) =
    val response = app.run(request).unsafeRunSync()
    val body = response.as[String].unsafeRunSync()
    (response.status, parse(body).fold(e => fail(s"not JSON: $body ($e)"), identity))

  def get(path: String): (Status, Json) = call(Request[IO](Method.GET, Uri.unsafeFromString(path)))

  def as[A: Decoder](json: Json): A = json.as[A].fold(e => fail(s"cannot decode $json: $e"), identity)

  def sql(statement: String): Unit = runScript(statement + ";\n")

  /** The published recall tables, empty. */
  def publishRecalls(): Unit =
    sql("""CREATE TABLE IF NOT EXISTS recall_notice (recall_number VARCHAR PRIMARY KEY, rxcui VARCHAR,
          classification VARCHAR NOT NULL, status VARCHAR NOT NULL, reason VARCHAR, product_text VARCHAR,
          code_text VARCHAR, firm VARCHAR, report_date DATE NOT NULL, source_url VARCHAR, ndcs INT NOT NULL,
          lots INT NOT NULL, all_lots BOOLEAN NOT NULL, lot_range BOOLEAN NOT NULL)""")
    sql("""CREATE TABLE IF NOT EXISTS recall_code (recall_number VARCHAR NOT NULL, kind VARCHAR NOT NULL,
          code VARCHAR NOT NULL, product VARCHAR, field VARCHAR NOT NULL, found VARCHAR NOT NULL,
          found_at INT NOT NULL)""")
