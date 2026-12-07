package medsignal.api

import java.util.UUID

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.parser.parse
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.implicits.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class UnpublishedSpec extends AnyFlatSpec with should.Matchers:

  private val xa = Database.transactor(
    AppConfig(
      s"jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "sa",
      "",
      0
    )
  )

  behavior of "the API before the first publish"

  it should "answer 503 with an ApiError" in {
    val response = Routes
      .api(xa)
      .orNotFound
      .run(Request[IO](Method.GET, Uri.unsafeFromString("/api/signals")))
      .unsafeRunSync()
    response.status shouldBe Status.ServiceUnavailable
    parse(response.as[String].unsafeRunSync()).flatMap(_.as[ApiError]) shouldBe Right(
      ApiError(Respond.NotPublished)
    )
  }
