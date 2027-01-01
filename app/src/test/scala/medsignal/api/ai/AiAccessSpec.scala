package medsignal.api.ai

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import medsignal.api.auth.{Access, Role, SecurityHeaders, SignInSpecBase}
import org.http4s.*

/** The routes behind the real guard. */
class AiAccessSpec extends SignInSpecBase:

  private val site = new Site()
  AiTables.run(site.transactor, AiTables.publish)

  private val guarded: HttpApp[IO] = SecurityHeaders(
    site.signIn.protect(site.signIn.routes <+> AiRoutes.routes(site.transactor)).orNotFound
  )

  private val admin = site.setUp()
  private val viewer = site.add(admin, "vera", "viewer")._2
  private val pharmacist = site.add(admin, "phil", "pharmacist")._2

  private def send(
      method: Method,
      path: String,
      cookie: Option[String],
      body: Option[Json] = None
  ): (Status, Json) =
    val plain = Request[IO](method, Uri.unsafeFromString(path))
    val withBody = body.fold(plain)(b => plain.withEntity(b.noSpaces))
    val request = cookie.fold(withBody)(c => withBody.addCookie("medsignal_session", c))
    val response = guarded.run(request).unsafeRunSync()
    val text = response.as[String].unsafeRunSync()
    (response.status, parse(text).getOrElse(Json.fromString(text)))

  private def decision: Json =
    val reading = send(Method.GET, "/api/ai/drugs/1373458", Some(viewer))._2
    val key = as[DrugReading](reading).findings.head.key
    DecisionRequest("1373458", "FOURNIER'S GANGRENE", "confirm", None, key).asJson

  behavior of "who may use the AI routes"

  it should "let a viewer read, and ask for a pharmacist to decide" in {
    List("drugs/1373458", "signals", "health").foreach { path =>
      Access.need(Method.GET, List("api", "ai") ++ path.split('/')) shouldBe Some(Role.Viewer)
    }
    Access.need(Method.POST, List("api", "ai", "decisions")) shouldBe Some(Role.Pharmacist)
  }

  it should "refuse a person who is not signed in" in {
    send(Method.GET, "/api/ai/signals", None)._1 shouldBe Status.Unauthorized
    send(Method.POST, "/api/ai/decisions", None, Some(decision))._1 shouldBe Status.Unauthorized
  }

  it should "refuse a viewer's decision" in {
    send(Method.POST, "/api/ai/decisions", Some(viewer), Some(decision))._1 shouldBe Status.Forbidden
    as[ReviewList](send(Method.GET, "/api/ai/signals", Some(viewer))._2).decided shouldBe Nil
  }

  it should "take a pharmacist's and an admin's, under their own names" in {
    List(pharmacist -> "Name of phil", admin -> "Ada Boss").foreach { (cookie, name) =>
      val (status, json) = send(Method.POST, "/api/ai/decisions", Some(cookie), Some(decision))
      status shouldBe Status.Created
      as[ReviewDecision](json).user shouldBe name
    }
  }
