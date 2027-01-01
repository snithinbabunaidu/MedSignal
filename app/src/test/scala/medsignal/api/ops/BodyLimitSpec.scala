package medsignal.api.ops

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import fs2.Stream
import org.http4s.*
import org.http4s.implicits.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class BodyLimitSpec extends AnyFlatSpec with Matchers:

  private val app = BodyLimit(
    HttpApp[IO](_.as[String].map(s => Response[IO]().withEntity(s.length.toString)))
  )

  private def post(path: String, size: Long, told: Boolean): Status =
    val body = Stream.constant[IO, Byte]('x'.toByte).take(size)
    val request = Request[IO](Method.POST, Uri.unsafeFromString(path)).withBodyStream(body)
    val sent = if told then request.putHeaders(headers.`Content-Length`.unsafeFromLong(size)) else request
    app.run(sent).unsafeRunSync().status

  "a body" should "be refused above the limit, with or without its length" in {
    List(true, false).foreach { told =>
      post("/api/pulls/1/confirm", BodyLimit.Other, told) shouldBe Status.Ok
      post("/api/pulls/1/confirm", BodyLimit.Other + 1, told) shouldBe Status.PayloadTooLarge
      post("/api/purchases", BodyLimit.Other + 1, told) shouldBe Status.Ok
    }
    post("/api/site/formulary", BodyLimit.Files + 1, told = true) shouldBe Status.PayloadTooLarge
  }
