package medsignal.api.auth

import java.time.{Clock, Duration, Instant, ZoneId, ZoneOffset}
import java.util.concurrent.atomic.AtomicReference

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.implicits.*
import com.comcast.ip4s.*
import io.circe.Json
import io.circe.parser.parse
import medsignal.api.{ApiSpecBase, Routes}
import org.http4s.*
import org.http4s.dsl.io.*
import org.typelevel.ci.CIString

/** A clock the test moves by hand. */
final class TestClock extends Clock:
  private val at = new AtomicReference(Instant.parse("2027-01-01T08:00:00Z"))
  def advance(by: Duration): Unit = { at.updateAndGet(_.plus(by)); () }
  override def instant(): Instant = at.get
  override def getZone: ZoneId = ZoneOffset.UTC
  override def withZone(zone: ZoneId): Clock = this

/** Each site has its own database. Hashing uses few iterations, except where the real number is the point. */
abstract class SignInSpecBase extends ApiSpecBase:

  val Password = "correct horse battery"

  /** What the admin gives; the person replaces it with `Password`. */
  val First = "a first long secret"
  val Local = "127.0.0.1"

  /** The request as the server would see it from this address. */
  def from(request: Request[IO], address: String): Request[IO] =
    val server = SocketAddress(ip"10.0.0.1", port"8080")
    val client = SocketAddress(IpAddress.fromString(address).getOrElse(fail(address)), port"50000")
    request.withAttribute(Request.Keys.ConnectionInfo, Request.Connection(server, client, secure = false))

  final class Site(
      settings: AuthSettings = AuthSettings(iterations = 1000),
      val throttle: Throttle = Throttle.create()
  ):
    val clock = new TestClock
    private val db = new ApiSpecBase {}
    val transactor = db.xa
    Routes.ensureTables.transact(transactor).unsafeRunSync()
    val signIn = new SignIn(transactor, settings, clock, throttle)

    // stand-ins for write routes of other parts, for the role rules
    private val others: HttpRoutes[IO] = HttpRoutes.of[IO] {
      case request @ POST -> Root / "api" / "pulls" / _ / "confirm" => Ok(name(request))
      case request @ POST -> Root / "api" / "things"                => Ok(name(request))
      case PUT -> Root / "api" / "alert-settings"                   => Ok("\"saved\"")
      case GET -> Root / "api" / "alert-settings"                   => Ok("\"read\"")
      case GET -> Root / "api" / "ready"                            => Ok("\"ready\"")
    }
    private def name(request: Request[IO]): String = s"\"${Identity.name(request, "typed")}\""

    private val pages: HttpRoutes[IO] = HttpRoutes.of[IO] { case GET -> Root / "login.html" => Ok("page") }

    val app: HttpApp[IO] = SecurityHeaders((signIn.protect(signIn.routes <+> others) <+> pages).orNotFound)

    def send(request: Request[IO]): Response[IO] = app.run(request).unsafeRunSync()

    def request(
        method: Method,
        path: String,
        cookie: Option[String] = None,
        body: Option[String] = None,
        headers: Map[String, String] = Map.empty,
        address: String = Local
    ): (Status, Json, Response[IO]) =
      val plain = Request[IO](method, Uri.unsafeFromString(path))
      val withBody = body.fold(plain)(plain.withEntity(_))
      val withCookie = cookie.fold(withBody)(c => withBody.addCookie("medsignal_session", c))
      val sent = headers.foldLeft(withCookie)((r, h) => r.putHeaders(Header.Raw(CIString(h._1), h._2)))
      val response = send(from(sent, address))
      val text = response.as[String].unsafeRunSync()
      (response.status, parse(text).getOrElse(Json.fromString(text)), response)

    def session(response: Response[IO]): String =
      response.cookies.find(_.name == "medsignal_session").map(_.content).getOrElse(fail("no cookie"))

    def credentials(username: String, password: String, name: String = ""): String =
      Json
        .obj(
          "username" -> Json.fromString(username),
          "password" -> Json.fromString(password),
          "name" -> Json.fromString(name)
        )
        .noSpaces

    def setUp(): String =
      val (status, _, response) =
        request(Method.POST, "/api/auth/setup", body = Some(credentials("boss", Password, "Ada Boss")))
      status shouldBe Status.Created
      session(response)

    def login(
        username: String,
        password: String = Password,
        address: String = Local
    ): (Status, Json, Response[IO]) =
      val sent = Some(credentials(username, password))
      request(Method.POST, "/api/auth/login", body = sent, address = address)

    /** Adds a person, who signs in and chooses their own password; returns their id and session. */
    def add(admin: String, username: String, role: String): (String, String) =
      val body =
        s"""{"username":"$username","password":"$First","name":"Name of $username","role":"$role"}"""
      val (status, json, _) = request(Method.POST, "/api/users", Some(admin), Some(body))
      status shouldBe Status.Created
      val id = json.hcursor.get[String]("userId").fold(e => fail(e), identity)
      val cookie = session(login(username, First)._3)
      val own = s"""{"current":"$First","password":"$Password"}"""
      request(Method.POST, "/api/auth/password", Some(cookie), Some(own))._1 shouldBe Status.Ok
      (id, cookie)

    def me(cookie: String): Status = request(Method.GET, "/api/auth/me", Some(cookie))._1

    def audit(admin: String): List[AuditEvent] =
      as[AuditList](request(Method.GET, "/api/audit?limit=500", Some(admin))._2).events
