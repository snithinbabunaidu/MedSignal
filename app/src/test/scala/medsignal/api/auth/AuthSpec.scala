package medsignal.api.auth

import java.time.Duration

import scala.concurrent.duration.DurationInt

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.implicits.*
import io.circe.Json
import org.http4s.*
import org.http4s.implicits.*
import org.typelevel.ci.CIString

class AuthSpec extends SignInSpecBase:

  private def message(json: Json): String = json.hcursor.get[String]("error").getOrElse("")

  // ---------- setup ----------

  "setup" should "make the first admin once and then be impossible" in {
    val site = new Site
    as[SetupState](site.request(Method.GET, "/api/auth/setup")._2).needed shouldBe true
    val admin = site.setUp()
    val me = as[Me](site.request(Method.GET, "/api/auth/me", Some(admin))._2)
    (me.username, me.name, me.role) shouldBe (("boss", "Ada Boss", "admin"))
    as[SetupState](site.request(Method.GET, "/api/auth/setup")._2).needed shouldBe false
    val again = site.request(
      Method.POST,
      "/api/auth/setup",
      body = Some(site.credentials("intruder", Password, "In Truder"))
    )
    again._1 shouldBe Status.Conflict
    site.login("intruder")._1 shouldBe Status.Unauthorized
  }

  it should "give exactly one admin when several set up at once" in {
    val site = new Site
    val attempts = (1 to 8).toList.parTraverse { n =>
      val request = Request[IO](Method.POST, uri"/api/auth/setup")
        .withEntity(site.credentials(s"admin$n", Password, s"Person $n"))
      site.app.run(from(request, Local))
    }
    val statuses = attempts.unsafeRunSync().map(_.status)
    statuses.count(_ == Status.Created) shouldBe 1
    statuses.count(_ == Status.Conflict) shouldBe 7
    sql"SELECT COUNT(*) FROM app_user".query[Int].unique.transact(site.transactor).unsafeRunSync() shouldBe 1
  }

  it should "refuse a short password, one with the username, and a bad username" in {
    val site = new Site
    def attempt(user: String, password: String) =
      site.request(Method.POST, "/api/auth/setup", body = Some(site.credentials(user, password)))._1
    attempt("boss", "elevenchars") shouldBe Status.BadRequest
    attempt("boss", "my-BOSS-password") shouldBe Status.BadRequest
    attempt("bo", Password) shouldBe Status.BadRequest
    attempt("boss", "aaaaaaaaaaaa") shouldBe Status.Created // length only, no composition rules
  }

  // ---------- setup code and address ----------

  private def trySetUp(
      site: Site,
      address: String,
      code: Option[String] = None,
      headers: Map[String, String] = Map.empty
  ): (Status, Json) =
    val fields = List("username" -> "boss", "password" -> Password) ++ code.map("code" -> _)
    val body = Json.obj(fields.map((k, v) => k -> Json.fromString(v))*).noSpaces
    val (status, json, _) =
      site.request(Method.POST, "/api/auth/setup", body = Some(body), headers = headers, address = address)
    (status, json)

  "setup without a code" should "be allowed only from the server itself" in {
    val site = new Site
    as[SetupState](site.request(Method.GET, "/api/auth/setup")._2) shouldBe SetupState(true, false)
    val (status, json) = trySetUp(site, "203.0.113.9")
    status shouldBe Status.Forbidden
    message(json) should include("MEDSIGNAL_SETUP_CODE")
    // forwarded by a proxy nobody said to trust
    trySetUp(site, Local, headers = Map("X-Forwarded-For" -> "203.0.113.9"))._1 shouldBe Status.Forbidden
    trySetUp(site, "::1")._1 shouldBe Status.Created
  }

  it should "use the proxy's last hop when the proxy is trusted" in {
    val site = new Site(AuthSettings(iterations = 1000, trustProxy = true))
    def via(hops: String) = trySetUp(site, Local, headers = Map("X-Forwarded-For" -> hops))._1
    via("127.0.0.1, 203.0.113.9") shouldBe Status.Forbidden
    via("127.0.0.1") shouldBe Status.Created
  }

  "setup with a code" should "need that code, from anywhere, and limit wrong ones" in {
    val site = new Site(AuthSettings(iterations = 1000, setupCode = Some("let-me-in-42")))
    as[SetupState](site.request(Method.GET, "/api/auth/setup")._2) shouldBe SetupState(true, true)
    trySetUp(site, Local)._1 shouldBe Status.Forbidden
    (1 to 4).foreach(_ => trySetUp(site, Local, Some("guess"))._1 shouldBe Status.Forbidden)
    trySetUp(site, Local, Some("let-me-in-42"))._1 shouldBe Status.TooManyRequests
    trySetUp(site, "203.0.113.9", Some("let-me-in-42"))._1 shouldBe Status.Created
    val loaded =
      AuthSettings.load(Map("MEDSIGNAL_SETUP_CODE" -> " abc ", "MEDSIGNAL_TRUST_PROXY" -> "true"))
    (loaded.setupCode, loaded.trustProxy) shouldBe ((Some("abc"), true))
    AuthSettings.load(Map("MEDSIGNAL_SETUP_CODE" -> "")).setupCode shouldBe None
  }

  // ---------- passwords and tokens ----------

  "a password" should "be stored as salted PBKDF2 with 600000 iterations and its parameters" in {
    val site = new Site(AuthSettings())
    site.setUp()
    val stored =
      sql"SELECT password_hash FROM app_user".query[String].unique.transact(site.transactor).unsafeRunSync()
    stored should startWith("pbkdf2-sha256$600000$")
    stored should not include Password
    val parsed = Passwords.parse(stored).getOrElse(fail("unreadable"))
    parsed.salt.length shouldBe 16
    Passwords.matches(Password, parsed) shouldBe true
    Passwords.matches(Password + "x", parsed) shouldBe false
    Passwords.hash(Password, 1000).text should not be Passwords.hash(Password, 1000).text
  }

  "a session" should "store only the hash of its token and set a strict cookie" in {
    val site = new Site
    val (_, _, response) =
      site.request(Method.POST, "/api/auth/setup", body = Some(site.credentials("boss", Password)))
    val cookie = response.cookies.find(_.name == "medsignal_session").getOrElse(fail("no cookie"))
    cookie.httpOnly shouldBe true
    cookie.sameSite shouldBe Some(SameSite.Strict)
    cookie.secure shouldBe false
    java.util.Base64.getUrlDecoder.decode(cookie.content).length shouldBe 32
    val stored =
      sql"SELECT token_hash FROM app_session".query[String].unique.transact(site.transactor).unsafeRunSync()
    stored should not be cookie.content
    stored shouldBe Accounts.tokenHash(cookie.content)
  }

  it should "be sent over HTTPS only when configured" in {
    val site = new Site(AuthSettings(secureCookie = true, iterations = 1000))
    val (_, _, response) =
      site.request(Method.POST, "/api/auth/setup", body = Some(site.credentials("boss", Password)))
    response.cookies.head.secure shouldBe true
    AuthSettings.load(Map("MEDSIGNAL_COOKIE_SECURE" -> "true")).secureCookie shouldBe true
    AuthSettings.load(Map.empty) shouldBe AuthSettings()
    val custom = AuthSettings.load(
      Map("MEDSIGNAL_SESSION_IDLE_MINUTES" -> "5", "MEDSIGNAL_SESSION_HOURS" -> "nonsense")
    )
    custom.idle shouldBe Duration.ofMinutes(5)
    custom.absolute shouldBe Duration.ofHours(12)
  }

  it should "end after 30 idle minutes" in {
    val site = new Site
    val admin = site.setUp()
    site.clock.advance(Duration.ofMinutes(29))
    site.me(admin) shouldBe Status.Ok
    site.clock.advance(Duration.ofMinutes(29))
    site.me(admin) shouldBe Status.Ok
    site.clock.advance(Duration.ofMinutes(30))
    site.me(admin) shouldBe Status.Unauthorized
  }

  it should "end after 12 hours however busy" in {
    val site = new Site
    val admin = site.setUp()
    (1 to 35).foreach { _ =>
      site.clock.advance(Duration.ofMinutes(20))
      site.me(admin) shouldBe Status.Ok
    }
    site.clock.advance(Duration.ofMinutes(20))
    site.me(admin) shouldBe Status.Unauthorized
  }

  it should "end at sign-out" in {
    val site = new Site
    val admin = site.setUp()
    val (status, _, response) = site.request(Method.POST, "/api/auth/logout", Some(admin))
    status shouldBe Status.Ok
    response.cookies.head.maxAge shouldBe Some(0L)
    site.me(admin) shouldBe Status.Unauthorized
    site.audit(site.session(site.login("boss")._3)).map(_.action) should contain("sign_out")
  }

  // ---------- sign-in ----------

  "login" should "answer the same for an unknown user, a wrong password and a disabled account" in {
    val site = new Site
    val admin = site.setUp()
    val (id, _) = site.add(admin, "gone", "viewer")
    site.request(Method.POST, s"/api/users/$id/disabled", Some(admin), Some("""{"disabled":true}"""))
    val answers = List(site.login("nobody"), site.login("boss", "wrong password!!"), site.login("gone"))
    answers.map(_._1).distinct shouldBe List(Status.Unauthorized)
    answers.map(_._2).distinct should have size 1
    answers.foreach(_._3.cookies shouldBe empty)
    // what was typed for an unknown name is not kept
    val failed = site.audit(admin).filter(_.action == "sign_in_failed")
    failed should have size 3
    failed.flatMap(_.subject) should contain theSameElementsAs List("boss", "gone")
  }

  it should "lock a username after five failures, known or not, and back off" in {
    val site = new Site
    site.setUp()
    List("boss", "nobody").foreach { user =>
      (1 to 5).foreach(_ => site.login(user, "wrong password!!")._1 shouldBe Status.Unauthorized)
      val (status, json, response) = site.login(user)
      status shouldBe Status.TooManyRequests
      message(json) should include("Try again in 1 minute.")
      response.headers.get(CIString("Retry-After")).map(_.head.value) shouldBe Some("60")
    }
    site.clock.advance(Duration.ofSeconds(61))
    site.login("boss", "wrong password!!")._1 shouldBe Status.Unauthorized
    message(site.login("boss")._2) should include("2 minutes")
    site.clock.advance(Duration.ofSeconds(121))
    site.login("boss")._1 shouldBe Status.Ok
    site.login("boss", "wrong password!!")._1 shouldBe Status.Unauthorized // the count starts again
  }

  it should "limit one address over all usernames, without holding back another" in {
    val site = new Site
    site.setUp()
    val stranger = "203.0.113.9"
    (1 to ThrottleRules.AddressFree).foreach { n =>
      site.login(s"guess$n", address = stranger)._1 shouldBe Status.Unauthorized
    }
    site.login("boss", address = stranger)._1 shouldBe Status.TooManyRequests
    site.login("boss", address = "198.51.100.4")._1 shouldBe Status.Ok
  }

  it should "never let a stranger's failures lock the owner out" in {
    val site = new Site
    site.setUp()
    // one address locks itself on the name, then many others guess at it
    (1 to 8).foreach(_ => site.login("boss", "wrong password!!", "203.0.113.9"))
    (1 to 40).foreach(n => site.login("boss", "wrong password!!", s"192.0.2.$n"))
    site.login("boss", address = "203.0.113.9")._1 shouldBe Status.TooManyRequests
    site.login("boss", address = "198.51.100.4")._1 shouldBe Status.Ok
    // with the name under attack, an address gets one miss before it waits
    site.login("boss", "wrong password!!", "198.51.100.5")._1 shouldBe Status.Unauthorized
    site.login("boss", address = "198.51.100.5")._1 shouldBe Status.TooManyRequests
  }

  it should "count an IPv6 /64 as one address" in {
    val site = new Site
    site.setUp()
    (1 to 5).foreach(n => site.login("boss", "wrong password!!", s"2001:db8::$n"))
    site.login("boss", address = "2001:db8::99")._1 shouldBe Status.TooManyRequests
    site.login("boss", address = "2001:db8:0:1::1")._1 shouldBe Status.Ok
  }

  it should "believe X-Forwarded-For only from a trusted proxy, and only its last hop" in {
    val request = from(Request[IO](Method.GET, uri"/api/ready"), "10.1.1.1")
      .putHeaders(Header.Raw(CIString("X-Forwarded-For"), "127.0.0.1, 203.0.113.9"))
    ClientAddress.key(request, trustProxy = false) shouldBe "10.1.1.1"
    ClientAddress.key(request, trustProxy = true) shouldBe "203.0.113.9"
  }

  it should "say it is busy rather than hash without limit, and count nothing" in {
    val site = new Site(throttle = Throttle.create(atOnce = 1, patience = 100.millis))
    site.setUp()
    val held = site.throttle.limited(IO.never[Unit]).start.unsafeRunSync()
    (1 to 7).foreach(_ => site.login("boss")._1 shouldBe Status.ServiceUnavailable)
    held.cancel.unsafeRunSync()
    site.login("boss")._1 shouldBe Status.Ok
  }

  it should "let parallel guesses through no more often than one by one" in {
    val site = new Site
    site.setUp()
    val guesses = (1 to 20).toList.parTraverse { _ =>
      val request = Request[IO](Method.POST, uri"/api/auth/login")
        .withEntity(site.credentials("boss", "wrong password!!"))
      site.app.run(from(request, Local))
    }
    guesses.unsafeRunSync().count(_.status == Status.Unauthorized) shouldBe ThrottleRules.PairFree
  }

  it should "refuse a body that is not the expected JSON or is too large" in {
    val site = new Site
    site.request(Method.POST, "/api/auth/login", body = Some("nonsense"))._1 shouldBe Status.BadRequest
    site.request(Method.POST, "/api/auth/login", body = Some("x" * 20000))._1 shouldBe Status.PayloadTooLarge
  }

  // ---------- the guard ----------

  "protect" should "answer 401 without a session on every other api route" in {
    val site = new Site
    site.setUp()
    List(
      Method.GET -> "/api/auth/me",
      Method.GET -> "/api/users",
      Method.GET -> "/api/audit",
      Method.POST -> "/api/things",
      Method.POST -> "/api/pulls/1/confirm",
      Method.GET -> "/api/nothing",
      Method.GET -> "/%61pi/users",
      Method.POST -> "/api/auth/logout"
    ).foreach { (method, path) =>
      val (status, json, _) = site.request(method, path)
      withClue(path)(status shouldBe Status.Unauthorized)
      message(json) shouldBe "Sign in first."
    }
    site.request(Method.GET, "/api/users", Some("made-up"))._1 shouldBe Status.Unauthorized
    site.request(Method.GET, "/api/ready")._1 shouldBe Status.Ok
  }

  it should "leave the pages open and give 404 JSON for an unknown api path after sign-in" in {
    val site = new Site
    val admin = site.setUp()
    site.request(Method.GET, "/login.html")._1 shouldBe Status.Ok
    site.request(Method.GET, "/missing.html")._1 shouldBe Status.NotFound
    val (status, json, _) = site.request(Method.GET, "/api/nothing", Some(admin))
    status shouldBe Status.NotFound
    message(json) should not be empty
  }

  it should "allow each role exactly what it may do" in {
    val site = new Site
    val admin = site.setUp()
    val viewer = site.add(admin, "vera", "viewer")._2
    val pharmacist = site.add(admin, "phil", "pharmacist")._2
    val ok = Status.Ok
    val no = Status.Forbidden
    val none = Status.NotFound
    val bad = Status.BadRequest
    // method, path, viewer, pharmacist, admin
    val matrix = List(
      (Method.GET, "/api/auth/me", ok, ok, ok),
      (Method.GET, "/api/alert-settings", no, no, ok),
      (Method.POST, "/api/pulls/7/confirm", ok, ok, ok),
      (Method.POST, "/api/things", no, ok, ok),
      (Method.PUT, "/api/alert-settings", no, no, ok),
      (Method.GET, "/api/users", no, no, ok),
      (Method.GET, "/api/audit", no, no, ok),
      // refused before any route is looked for
      (Method.DELETE, "/api/nothing", no, none, none),
      (Method.POST, "/api/users", no, no, bad),
      (Method.POST, "/api/users/x/role", no, no, bad)
    )
    matrix.foreach { (method, path, v, p, a) =>
      withClue(s"$method $path") {
        site.request(method, path, Some(viewer))._1 shouldBe v
        site.request(method, path, Some(pharmacist))._1 shouldBe p
        site.request(method, path, Some(admin))._1 shouldBe a
      }
    }
    val refused = site.audit(admin).filter(_.action == "access_refused")
    refused.flatMap(_.actor).distinct should contain theSameElementsAs List("Name of vera", "Name of phil")
    refused.flatMap(_.subject) should contain("POST /api/things")
  }

  it should "put the signed-in name on the request, over any typed one" in {
    val site = new Site
    val admin = site.setUp()
    site.request(Method.POST, "/api/things", Some(admin))._2 shouldBe Json.fromString("Ada Boss")
  }

  it should "refuse writes that a browser says came from another site" in {
    val site = new Site
    val admin = site.setUp()
    def post(headers: (String, String)*) =
      site.request(Method.POST, "/api/things", Some(admin), headers = headers.toMap)._1
    post() shouldBe Status.Ok
    post("Sec-Fetch-Site" -> "same-origin") shouldBe Status.Ok
    post("Origin" -> "http://med.local:8080", "Host" -> "med.local:8080") shouldBe Status.Ok
    post("Sec-Fetch-Site" -> "cross-site") shouldBe Status.Forbidden
    post("Sec-Fetch-Site" -> "same-site") shouldBe Status.Forbidden
    post("Origin" -> "http://evil.example", "Host" -> "med.local:8080") shouldBe Status.Forbidden
    post("Origin" -> "http://med.local:9999", "Host" -> "med.local:8080") shouldBe Status.Forbidden
    post("Origin" -> "null", "Host" -> "med.local:8080") shouldBe Status.Forbidden
    // sign-in too, so that nobody is signed into another account unawares
    val login = site.request(
      Method.POST,
      "/api/auth/login",
      body = Some(site.credentials("boss", Password)),
      headers = Map("Sec-Fetch-Site" -> "cross-site")
    )
    login._1 shouldBe Status.Forbidden
    val read =
      site.request(Method.GET, "/api/auth/me", Some(admin), headers = Map("Sec-Fetch-Site" -> "cross-site"))
    read._1 shouldBe Status.Ok
  }

  // ---------- accounts ----------

  "an admin" should "change a role and disable an account with effect at once" in {
    val site = new Site
    val admin = site.setUp()
    val (id, theirs) = site.add(admin, "phil", "pharmacist")
    def write = site.request(Method.POST, "/api/things", Some(theirs))._1
    def post(path: String, body: String) = site.request(Method.POST, path, Some(admin), Some(body))._1
    write shouldBe Status.Ok
    post(s"/api/users/$id/role", """{"role":"viewer"}""") shouldBe Status.Ok
    write shouldBe Status.Forbidden
    post(s"/api/users/$id/disabled", """{"disabled":true}""") shouldBe Status.Ok
    write shouldBe Status.Unauthorized
    post(s"/api/users/$id/disabled", """{"disabled":false}""") shouldBe Status.Ok
    write shouldBe Status.Unauthorized // the old session does not come back
    site.login("phil")._1 shouldBe Status.Ok
    val actions = site.audit(admin).map(_.action)
    List("user_created", "role_changed", "user_disabled", "user_enabled", "sign_in").foreach { action =>
      actions should contain(action)
    }
  }

  it should "reset a password, which ends sessions and lifts a lock" in {
    val site = new Site
    val admin = site.setUp()
    val (id, theirs) = site.add(admin, "phil", "pharmacist")
    (1 to 5).foreach(_ => site.login("phil", "wrong password!!"))
    def reset(password: String) =
      val body = s"""{"password":"$password"}"""
      site.request(Method.POST, s"/api/users/$id/password", Some(admin), Some(body))._1
    reset("short") shouldBe Status.BadRequest
    reset("a new long secret") shouldBe Status.Ok
    site.me(theirs) shouldBe Status.Unauthorized
    val (status, who, response) = site.login("phil", "a new long secret")
    status shouldBe Status.Ok
    who.hcursor.get[Boolean]("mustChange") shouldBe Right(true)
    val once = Some(site.session(response))
    site.request(Method.GET, "/api/recalls", once)._1 shouldBe Status.Forbidden
    site.audit(admin).map(_.action) should contain("password_reset")
  }

  it should "keep at least one active admin" in {
    val site = new Site
    val admin = site.setUp()
    val id = as[Me](site.request(Method.GET, "/api/auth/me", Some(admin))._2).userId
    def post(path: String, body: String) = site.request(Method.POST, path, Some(admin), Some(body))._1
    post(s"/api/users/$id/role", """{"role":"viewer"}""") shouldBe Status.Conflict
    post(s"/api/users/$id/disabled", """{"disabled":true}""") shouldBe Status.Conflict
    post("/api/users/none/role", """{"role":"viewer"}""") shouldBe Status.NotFound
    site.add(admin, "second", "admin")
    post(s"/api/users/$id/role", """{"role":"viewer"}""") shouldBe Status.Ok
  }

  it should "not give two people one username or name" in {
    val site = new Site
    val admin = site.setUp()
    def create(user: String, name: String) =
      val body = s"""{"username":"$user","name":"$name","password":"$Password","role":"viewer"}"""
      site.request(Method.POST, "/api/users", Some(admin), Some(body))._1
    create("BOSS", "Someone Else") shouldBe Status.Conflict
    create("other", "ada boss") shouldBe Status.Conflict
    create("other", "Other Person") shouldBe Status.Created
    val listed = site.request(Method.GET, "/api/users", Some(admin))
    as[UserList](listed._2).users.map(_.username) shouldBe List("boss", "other")
    listed._2.noSpaces should not include "pbkdf2"
  }

  "a person" should "change their own password, ending their other sessions" in {
    val site = new Site
    val admin = site.setUp()
    val first = site.add(admin, "vera", "viewer")._2
    val second = site.session(site.login("vera")._3)
    def change(current: String) =
      val body = s"""{"current":"$current","password":"my own long secret"}"""
      site.request(Method.POST, "/api/auth/password", Some(second), Some(body))._1
    change("wrong password!!") shouldBe Status.BadRequest
    change(Password) shouldBe Status.Ok
    site.me(first) shouldBe Status.Unauthorized
    site.me(second) shouldBe Status.Ok
    site.login("vera", "my own long secret")._1 shouldBe Status.Ok
  }

  // ---------- background requests ----------

  "a background request" should "be answered but not keep the session alive" in {
    val site = new Site
    val admin = site.setUp()
    val background = Map("X-MedSignal-Background" -> "1")
    def poll = site.request(Method.GET, "/api/auth/me", Some(admin), headers = background)._1
    site.clock.advance(Duration.ofMinutes(20))
    poll shouldBe Status.Ok
    site.clock.advance(Duration.ofMinutes(10))
    poll shouldBe Status.Unauthorized
  }

  it should "count as activity when it is not a GET" in {
    val site = new Site
    val admin = site.setUp()
    site.clock.advance(Duration.ofMinutes(20))
    val headers = Map("X-MedSignal-Background" -> "1")
    site.request(Method.POST, "/api/things", Some(admin), headers = headers)._1 shouldBe Status.Ok
    site.clock.advance(Duration.ofMinutes(20))
    site.me(admin) shouldBe Status.Ok
  }

  // ---------- recovery ----------

  "ResetAdmin" should "re-enable an admin with a one-time password that must be changed" in {
    val site = new Site
    val admin = site.setUp()
    val (id, theirs) = site.add(admin, "phil", "viewer")
    site.request(Method.POST, s"/api/users/$id/disabled", Some(admin), Some("""{"disabled":true}"""))
    val once =
      ResetAdmin.reset(site.transactor, "Phil", 1000, site.clock).unsafeRunSync().getOrElse(fail("no"))
    once.length should be >= 20
    site.me(theirs) shouldBe Status.Unauthorized
    val (status, json, response) = site.login("phil", once)
    status shouldBe Status.Ok
    val me = as[Me](json)
    (me.role, me.mustChange) shouldBe (("admin", true))
    val session = site.session(response)
    site.request(Method.GET, "/api/users", Some(session))._1 shouldBe Status.Forbidden
    site.me(session) shouldBe Status.Ok
    def change(next: String) =
      val body = s"""{"current":"$once","password":"$next"}"""
      site.request(Method.POST, "/api/auth/password", Some(session), Some(body))._1
    change(once) shouldBe Status.BadRequest
    change("my own long secret") shouldBe Status.Ok
    site.request(Method.GET, "/api/users", Some(session))._1 shouldBe Status.Ok
    site.audit(session).map(_.action) should contain("admin_reset")
  }

  it should "add the account when it is new, and refuse a bad username" in {
    val site = new Site
    val once = ResetAdmin.reset(site.transactor, "rescue", 1000).unsafeRunSync().getOrElse(fail("no"))
    as[Me](site.login("rescue", once)._2).role shouldBe "admin"
    ResetAdmin.reset(site.transactor, "x", 1000).unsafeRunSync().isLeft shouldBe true
  }

  it should "end the sessions of the account it resets" in {
    val site = new Site
    val admin = site.setUp()
    ResetAdmin.reset(site.transactor, "boss", 1000).unsafeRunSync().isRight shouldBe true
    site.me(admin) shouldBe Status.Unauthorized
  }

  // ---------- headers and pages ----------

  "SecurityHeaders" should "be on every response, with no-store on the api" in {
    val site = new Site
    def header(path: String, name: String) =
      val response = site.send(Request[IO](Method.GET, Uri.unsafeFromString(path)))
      response.headers.get(CIString(name)).map(_.head.value)
    val csp = header("/login.html", "Content-Security-Policy").getOrElse(fail("no CSP"))
    csp should include("default-src 'self'")
    csp should include("script-src 'self';")
    csp should include("frame-ancestors 'none'")
    header("/login.html", "X-Content-Type-Options") shouldBe Some("nosniff")
    header("/api/users", "Referrer-Policy") shouldBe Some("same-origin")
    header("/login.html", "Permissions-Policy").getOrElse("") should include("camera=(self)")
    header("/api/users", "Cache-Control") shouldBe Some("no-store")
    header("/login.html", "Cache-Control") shouldBe None
  }

  private def resource(path: String): String =
    new String(getClass.getResourceAsStream(path).readAllBytes(), "UTF-8")

  "the sign-in pages" should "follow ?next= only to a page of this site" in {
    val pattern = """const NEXT_PAGE = /(.*)/;""".r
      .findFirstMatchIn(resource("/web/js/login.js"))
      .map(_.group(1).r)
      .getOrElse(fail("no NEXT_PAGE"))
    List("index.html", "case.html?recall=D-1-2026", "admin.html#x", "report-recall.html?n=D%201").foreach {
      ok =>
        withClue(ok)(pattern.matches(ok) shouldBe true)
    }
    List(
      "https://evil.example",
      "//evil.example",
      "//evil.example/a.html",
      "/\\evil.example",
      "\\\\evil.example\\a.html",
      "javascript:alert(1)",
      "data:text/html,x",
      "../a.html",
      "a.html/../../x",
      "evil.example/a.html",
      " index.html",
      "index.html\n//evil.example",
      ""
    ).foreach(bad => withClue(bad)(pattern.matches(bad) shouldBe false))
  }

  it should "have no inline script or handler" in {
    List("/web/login.html", "/web/admin.html").foreach { page =>
      val html = resource(page)
      """<script(?![^>]*\ssrc=)""".r.findFirstIn(html) shouldBe None
      """\son[a-z]+\s*=""".r.findFirstIn(html) shouldBe None
    }
  }
