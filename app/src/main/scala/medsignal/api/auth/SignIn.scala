package medsignal.api.auth

import java.security.MessageDigest
import java.sql.SQLException
import java.time.{Clock, Duration, LocalDateTime}

import cats.data.OptionT
import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.{Codec, Decoder}
import io.circe.parser.decode
import medsignal.api.Respond
import org.http4s.{HttpRoutes, Method, Request, Response, ResponseCookie, SameSite, Status}
import org.http4s.circe.*
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory
import org.typelevel.ci.CIString

/** How sessions and passwords behave.
  *
  * @param secureCookie
  *   sends the session cookie over HTTPS only. It MUST be true wherever the app is reached through HTTPS
  *   (`MEDSIGNAL_COOKIE_SECURE=true`); leave it false only for plain HTTP on a local machine.
  */
final case class AuthSettings(
    idle: Duration = Duration.ofMinutes(30),
    absolute: Duration = Duration.ofHours(12),
    secureCookie: Boolean = false,
    iterations: Int = Passwords.Iterations,
    setupCode: Option[String] = None,
    trustProxy: Boolean = false
)

object AuthSettings:

  /** `MEDSIGNAL_SESSION_IDLE_MINUTES`, `MEDSIGNAL_SESSION_HOURS`, `MEDSIGNAL_COOKIE_SECURE`,
    * `MEDSIGNAL_SETUP_CODE` and `MEDSIGNAL_TRUST_PROXY` (see [[ClientAddress]]). A number that is not
    * positive keeps the default.
    */
  def load(env: Map[String, String] = sys.env): AuthSettings =
    def positive(name: String): Option[Long] = env.get(name).flatMap(_.trim.toLongOption).filter(_ > 0)
    def on(name: String): Boolean = env.get(name).exists(_.trim.equalsIgnoreCase("true"))
    val default = AuthSettings()
    AuthSettings(
      positive("MEDSIGNAL_SESSION_IDLE_MINUTES").fold(default.idle)(Duration.ofMinutes),
      positive("MEDSIGNAL_SESSION_HOURS").fold(default.absolute)(Duration.ofHours),
      on("MEDSIGNAL_COOKIE_SECURE"),
      setupCode = env.get("MEDSIGNAL_SETUP_CODE").map(_.trim).filter(_.nonEmpty),
      trustProxy = on("MEDSIGNAL_TRUST_PROXY")
    )

final case class Credentials(username: String, password: String, name: Option[String], code: Option[String])
    derives Codec.AsObject
final case class NewUser(username: String, password: String, name: Option[String], role: String)
    derives Codec.AsObject
final case class RoleChange(role: String) derives Codec.AsObject
final case class DisabledChange(disabled: Boolean) derives Codec.AsObject
final case class PasswordReset(password: String) derives Codec.AsObject
final case class PasswordChange(current: String, password: String) derives Codec.AsObject

final case class SetupState(needed: Boolean, codeNeeded: Boolean) derives Codec.AsObject
final case class Me(userId: String, username: String, name: String, role: String, mustChange: Boolean)
    derives Codec.AsObject
final case class UserList(users: List[User]) derives Codec.AsObject
final case class AuditList(events: List[AuditEvent]) derives Codec.AsObject
final case class Done(ok: Boolean) derives Codec.AsObject

/** The sign-in, account and audit endpoints, and the guard in front of `/api`. */
final class SignIn(xa: Transactor[IO], settings: AuthSettings, clock: Clock, throttle: Throttle):

  private val log = LoggerFactory.getLogger(classOf[SignIn])

  val CookieName = "medsignal_session"

  private val MaxBody = 10000
  private val Wrong = "Wrong username or password."
  private val Taken = "That username or name is already in use."
  private val SetUp = "MedSignal is already set up. Sign in instead."

  private val now: IO[LocalDateTime] = IO(LocalDateTime.now(clock))

  private def audit(
      action: String,
      actor: Option[Identity],
      subject: Option[String] = None,
      detail: Option[String] = None
  ): ConnectionIO[Unit] = Audit.record(action, actor, subject, detail, clock)

  private def hash(password: String): IO[StoredPassword] =
    throttle.limited(IO.blocking(Passwords.hash(password, settings.iterations)))

  private def verify(password: String, stored: StoredPassword): IO[Boolean] =
    throttle.limited(IO.blocking(Passwords.matches(password, stored)))

  private def refuse(status: Status, message: String): IO[Response[IO]] = Respond.error(status, message)

  private def guarded(response: IO[Response[IO]]): IO[Response[IO]] =
    response.handleErrorWith {
      case _: Busy => refuse(Status.ServiceUnavailable, "The server is busy. Try again in a moment.")
      case e => IO(log.error("sign-in error", e)) *> refuse(Status.InternalServerError, "internal error")
    }

  /** True for a broken unique or primary key, on H2 and PostgreSQL alike. */
  private def duplicate(e: Throwable): Boolean =
    e match
      case sql: SQLException => Option(sql.getSQLState).exists(_.startsWith("23"))
      case _                 => false

  /** The body as `A`, read only up to a small limit since some of these routes are open. */
  private def body[A: Decoder](request: Request[IO])(use: A => IO[Response[IO]]): IO[Response[IO]] =
    request.body.take(MaxBody + 1L).compile.to(Array).flatMap { bytes =>
      if bytes.length > MaxBody then refuse(Status.PayloadTooLarge, "The request is too large.")
      else
        decode[A](new String(bytes, "UTF-8")) match
          case Left(_)      => refuse(Status.BadRequest, "The request could not be read.")
          case Right(value) => use(value)
    }

  private def token(request: Request[IO]): Option[String] =
    request.cookies.find(_.name == CookieName).map(_.content).filter(_.nonEmpty)

  private def cookie(value: String, maxAge: Long): ResponseCookie =
    ResponseCookie(
      CookieName,
      value,
      path = Some("/"),
      maxAge = Some(maxAge),
      httpOnly = true,
      secure = settings.secureCookie,
      sameSite = Some(SameSite.Strict)
    )

  private def me(user: User): ConnectionIO[Me] =
    Accounts.mustChange(user.userId).map(Me(user.userId, user.username, user.name, user.role, _))

  /** A new session for a password just checked; `None` when the account changed in between. */
  private def open(user: User, passwordHash: String): ConnectionIO[Option[String]] =
    for
      at <- FC.delay(LocalDateTime.now(clock))
      fresh <- FC.delay(Accounts.newToken())
      _ <- Accounts.closeExpired(at, settings.idle, settings.absolute)
      added <- Accounts.openSession(fresh, user.userId, passwordHash, at)
    yield Option.when(added == 1)(fresh)

  private def signedIn(status: Status, user: User, session: String): IO[Response[IO]] =
    me(user)
      .transact(xa)
      .flatMap(Respond.json(status, _))
      .map(_.addCookie(cookie(session, settings.absolute.toSeconds)))

  // ---------- setup, sign-in, sign-out ----------

  private def sameCode(typed: String, code: String): Boolean =
    def digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.getBytes("UTF-8"))
    MessageDigest.isEqual(digest(typed), digest(code))

  /** Who may make the first admin: whoever has the setup code, or, when none is set, someone on the server.
    */
  private def maySetUp(request: Request[IO], code: Option[String])(go: IO[Response[IO]]): IO[Response[IO]] =
    settings.setupCode match
      case None if ClientAddress.local(request, settings.trustProxy) => go
      case None                                                      =>
        refuse(
          Status.Forbidden,
          "The first admin can only be made on the server itself. To do it from here, set " +
            "MEDSIGNAL_SETUP_CODE on the server, restart MedSignal and enter that code."
        )
      case Some(expected) =>
        val attempt = IO(sameCode(code.fold("")(_.trim), expected)).map(right => (right, right))
        // counted like a username, but one that nobody can have
        throttled(request, "setup code")(attempt) {
          case true  => go
          case false => refuse(Status.Forbidden, "The setup code is wrong.")
        }

  private def setup(request: Request[IO]): IO[Response[IO]] =
    body[Credentials](request) { sent =>
      Accounts.any.transact(xa).flatMap {
        case true  => refuse(Status.Conflict, SetUp)
        case false =>
          maySetUp(request, sent.code) {
            Accounts
              .check(sent.username, sent.name)
              .flatMap((u, n) => Passwords.refusal(sent.password, u).toLeft((u, n))) match
              case Left(problem)           => refuse(Status.BadRequest, problem)
              case Right((username, name)) => createFirst(username, name, sent.password)
          }
      }
    }

  private def createFirst(username: String, name: String, password: String): IO[Response[IO]] =
    hash(password).flatMap { stored =>
      val transaction = Accounts.any.flatMap {
        case true  => Option.empty[(User, String)].pure[ConnectionIO]
        case false =>
          for
            _ <- Accounts.claimSetup
            at <- FC.delay(LocalDateTime.now(clock))
            user <- Accounts.create(username, name, Role.Admin, stored, at)
            actor = Identity(user.userId, user.name, Role.Admin)
            _ <- audit("user_created", Some(actor), Some(username), Some("first admin, role admin"))
            session <- open(user, stored.text)
            _ <- audit("sign_in", Some(actor), Some(username))
          yield session.map(user -> _)
      }
      transaction.transact(xa).attempt.flatMap {
        case Right(Some((user, session))) => signedIn(Status.Created, user, session)
        case Right(None)                  => refuse(Status.Conflict, SetUp)
        case Left(e) if duplicate(e)      => refuse(Status.Conflict, SetUp)
        case Left(e)                      => IO.raiseError(e)
      }
    }

  /** Runs `attempt` unless too many have failed. `attempt` answers true when the password was right. */
  private def throttled[A](request: Request[IO], username: String)(attempt: IO[(Boolean, A)])(
      answer: A => IO[Response[IO]]
  ): IO[Response[IO]] =
    val address = ClientAddress.key(request, settings.trustProxy)
    IO(clock.instant()).flatMap { at =>
      throttle.admit(username, address, at).flatMap {
        case Left(wait) =>
          val minutes = math.max(1L, (wait.getSeconds + 59) / 60)
          val unit = if minutes == 1 then "minute" else "minutes"
          refuse(Status.TooManyRequests, s"Too many failed attempts. Try again in $minutes $unit.")
            .map(_.putHeaders(org.http4s.Header.Raw(CIString("Retry-After"), (minutes * 60).toString)))
        case Right(()) =>
          attempt
            .onError { case _: Busy => throttle.withdraw(username, address) }
            .flatMap((right, result) => throttle.succeeded(username, address).whenA(right) *> answer(result))
      }
    }

  /** The same message and the same work for an unknown user, a wrong password and a disabled account. */
  private def login(request: Request[IO]): IO[Response[IO]] =
    body[Credentials](request) { sent =>
      val username = Accounts.normalise(sent.username).take(64)
      val attempt: IO[(Boolean, Option[(User, String)])] =
        for
          found <- Accounts.credentials(username).transact(xa)
          stored = found.flatMap((_, h) => Passwords.parse(h))
          right <- verify(
            sent.password.take(Passwords.MaxLength + 1),
            stored.getOrElse(Passwords.nobody(settings.iterations))
          )
          session <- found match
            case Some((user, passwordHash)) if right && !user.disabled =>
              val actor = Role.parse(user.role).map(Identity(user.userId, user.name, _))
              (open(user, passwordHash)
                .flatTap(_.traverse_(_ => audit("sign_in", actor, Some(username)))))
                .transact(xa)
                .map(_.map(user -> _))
            case _ =>
              // an unknown name is not written down: people sometimes type a password there
              audit(
                "sign_in_failed",
                None,
                found.map(_._1.username),
                Some(
                  found.fold("unknown username")((u, _) =>
                    if u.disabled then "account disabled" else "wrong password"
                  )
                )
              ).transact(xa).as(None)
        yield (session.isDefined, session)
      throttled(request, username)(attempt) {
        case Some((user, session)) => signedIn(Status.Ok, user, session)
        case None                  => refuse(Status.Unauthorized, Wrong)
      }
    }

  private def logout(request: Request[IO], actor: Identity): IO[Response[IO]] =
    (token(request).traverse_(Accounts.closeSession) *> audit("sign_out", Some(actor)))
      .transact(xa) *> Respond.json(Status.Ok, Done(true)).map(_.addCookie(cookie("", 0)))

  /** A person sets their own password, which ends their other sessions. A wrong current password is 400, not
    * 401, which would send the page to sign in again.
    */
  private def changePassword(request: Request[IO], actor: Identity): IO[Response[IO]] =
    body[PasswordChange](request) { sent =>
      Accounts.find(actor.userId).transact(xa).flatMap {
        case None       => refuse(Status.Unauthorized, "Sign in first.")
        case Some(user) =>
          val same = Option.when(sent.password == sent.current)(
            "Choose a password different from the current one."
          )
          Passwords.refusal(sent.password, user.username).orElse(same) match
            case Some(problem) => refuse(Status.BadRequest, problem)
            case None          =>
              val attempt =
                for
                  found <- Accounts.credentials(user.username).transact(xa)
                  stored = found.flatMap((_, h) => Passwords.parse(h))
                  right <- verify(
                    sent.current.take(Passwords.MaxLength + 1),
                    stored.getOrElse(Passwords.nobody(settings.iterations))
                  )
                  _ <-
                    if right then
                      hash(sent.password).flatMap { fresh =>
                        (Accounts.setPassword(user.userId, fresh, mustChange = false) *>
                          Accounts.closeSessions(user.userId, token(request)) *>
                          audit("password_changed", Some(actor), Some(user.username))).transact(xa)
                      }
                    else IO.unit
                yield (right, right)
              throttled(request, user.username)(attempt) {
                case true  => Respond.json(Status.Ok, Done(true))
                case false => refuse(Status.BadRequest, "The current password is wrong.")
              }
      }
    }

  // ---------- accounts ----------

  private def createUser(request: Request[IO], actor: Identity): IO[Response[IO]] =
    body[NewUser](request) { sent =>
      val checked = for
        names <- Accounts.check(sent.username, sent.name)
        role <- Role.parse(sent.role).toRight("The role must be viewer, pharmacist or admin.")
        _ <- Passwords.refusal(sent.password, names._1).toLeft(())
      yield (names._1, names._2, role)
      checked match
        case Left(problem)                 => refuse(Status.BadRequest, problem)
        case Right((username, name, role)) =>
          for
            stored <- hash(sent.password)
            at <- now
            made <- (Accounts.create(username, name, role, stored, at, mustChange = true) <*
              audit("user_created", Some(actor), Some(username), Some(s"role ${role.text}")))
              .transact(xa)
              .attempt
            response <- made match
              case Right(user)             => Respond.json(Status.Created, user)
              case Left(e) if duplicate(e) => refuse(Status.Conflict, Taken)
              case Left(e)                 => IO.raiseError(e)
          yield response
    }

  /** One change to one account, in one transaction with the admins locked, so that two admins cannot remove
    * each other and leave none.
    */
  private def change(userId: String, removesAdmin: User => Boolean)(
      apply: User => ConnectionIO[Unit]
  ): IO[Response[IO]] =
    val transaction: ConnectionIO[Either[(Status, String), User]] =
      Accounts.lockAdmins.flatMap { admins =>
        Accounts.find(userId).flatMap {
          case None       => (Status.NotFound, "There is no such user.").asLeft[User].pure[ConnectionIO]
          case Some(user) =>
            if removesAdmin(user) && admins.contains(userId) && admins.size <= 1 then
              (Status.Conflict, "Keep at least one active admin. Make another admin first.")
                .asLeft[User]
                .pure[ConnectionIO]
            else apply(user) *> Accounts.find(userId).map(_.getOrElse(user).asRight)
        }
      }
    transaction.transact(xa).flatMap {
      case Left((status, message)) => refuse(status, message)
      case Right(user)             => Respond.json(Status.Ok, user)
    }

  private def changeRole(request: Request[IO], actor: Identity, userId: String): IO[Response[IO]] =
    body[RoleChange](request) { sent =>
      Role.parse(sent.role) match
        case None       => refuse(Status.BadRequest, "The role must be viewer, pharmacist or admin.")
        case Some(role) =>
          change(userId, _ => role != Role.Admin) { user =>
            Accounts.setRole(userId, role) *>
              audit("role_changed", Some(actor), Some(user.username), Some(s"${user.role} to ${role.text}"))
          }
    }

  private def changeDisabled(request: Request[IO], actor: Identity, userId: String): IO[Response[IO]] =
    body[DisabledChange](request) { sent =>
      if sent.disabled && userId == actor.userId then
        refuse(Status.Conflict, "You cannot disable your own account.")
      else
        change(userId, _ => sent.disabled) { user =>
          Accounts.setDisabled(userId, sent.disabled) *>
            Accounts.closeSessions(userId).whenA(sent.disabled) *>
            audit(if sent.disabled then "user_disabled" else "user_enabled", Some(actor), Some(user.username))
        }
    }

  private def resetPassword(request: Request[IO], actor: Identity, userId: String): IO[Response[IO]] =
    body[PasswordReset](request) { sent =>
      Accounts.find(userId).transact(xa).flatMap {
        case None       => refuse(Status.NotFound, "There is no such user.")
        case Some(user) =>
          Passwords.refusal(sent.password, user.username) match
            case Some(problem) => refuse(Status.BadRequest, problem)
            case None          =>
              hash(sent.password).flatMap { stored =>
                (Accounts.setPassword(userId, stored, mustChange = userId != actor.userId) *>
                  Accounts.closeSessions(userId) *>
                  audit("password_reset", Some(actor), Some(user.username))).transact(xa)
              } *> throttle.clear(user.username) *> Respond.json(Status.Ok, user)
      }
    }

  // ---------- routes ----------

  /** The roles are checked by `protect`; here a route only needs to know who is acting. */
  private def as(request: Request[IO])(run: Identity => IO[Response[IO]]): IO[Response[IO]] =
    guarded(Identity.of(request).fold(refuse(Status.Unauthorized, "Sign in first."))(run))

  val routes: HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "auth" / "setup" =>
      guarded(
        Accounts.any
          .transact(xa)
          .flatMap(any => Respond.json(Status.Ok, SetupState(!any, settings.setupCode.isDefined)))
      )
    case request @ POST -> Root / "api" / "auth" / "setup" => guarded(setup(request))
    case request @ POST -> Root / "api" / "auth" / "login" => guarded(login(request))
    case request @ GET -> Root / "api" / "auth" / "me"     =>
      as(request) { who =>
        Accounts.find(who.userId).transact(xa).flatMap {
          case Some(user) => me(user).transact(xa).flatMap(Respond.json(Status.Ok, _))
          case None       => refuse(Status.Unauthorized, "Sign in first.")
        }
      }
    case request @ POST -> Root / "api" / "auth" / "logout"   => as(request)(logout(request, _))
    case request @ POST -> Root / "api" / "auth" / "password" => as(request)(changePassword(request, _))
    case request @ GET -> Root / "api" / "users"              =>
      as(request)(_ => Accounts.all.transact(xa).flatMap(u => Respond.json(Status.Ok, UserList(u))))
    case request @ POST -> Root / "api" / "users"                   => as(request)(createUser(request, _))
    case request @ POST -> Root / "api" / "users" / id / "role"     => as(request)(changeRole(request, _, id))
    case request @ POST -> Root / "api" / "users" / id / "disabled" =>
      as(request)(changeDisabled(request, _, id))
    case request @ POST -> Root / "api" / "users" / id / "password" =>
      as(request)(resetPassword(request, _, id))
    case request @ GET -> Root / "api" / "audit" =>
      val limit = request.params.get("limit").flatMap(_.toIntOption).fold(100)(_.max(1).min(500))
      as(request)(_ => Audit.recent(limit).transact(xa).flatMap(e => Respond.json(Status.Ok, AuditList(e))))
  }

  // ---------- the guard ----------

  /** A page's own polling says it is in the background, so that an unattended screen still signs out. */
  private def identify(request: Request[IO]): IO[Option[Identity]] =
    val background = request.method == Method.GET && header(request, "X-MedSignal-Background").contains("1")
    token(request) match
      case None        => IO.pure(None)
      case Some(value) =>
        now.flatMap(at =>
          Accounts.identify(value, at, settings.idle, settings.absolute, !background).transact(xa)
        )

  private def header(request: Request[IO], name: String): Option[String] =
    request.headers.get(CIString(name)).map(_.head.value)

  private def refused(request: Request[IO], who: Option[Identity], why: String): IO[Unit] =
    who.traverse_ { identity =>
      val what = s"${request.method.name} ${request.pathInfo.renderString}"
      audit("access_refused", Some(identity), Some(what), Some(why)).transact(xa)
    }

  private def pass(api: HttpRoutes[IO], request: Request[IO]): IO[Response[IO]] =
    api.run(request).getOrElseF(refuse(Status.NotFound, "There is no such address."))

  private def check(api: HttpRoutes[IO], request: Request[IO], path: List[String]): IO[Response[IO]] =
    val foreign = Access.records(request.method, path) && Access.crossSite(
      header(request, "Sec-Fetch-Site"),
      header(request, "Origin"),
      header(request, "Host")
    )
    if foreign then
      identify(request).flatMap(refused(request, _, "sent from another site")) *>
        refuse(Status.Forbidden, "This request came from another site and was refused.")
    else
      Access.need(request.method, path) match
        case None       => pass(api, request)
        case Some(role) =>
          identify(request).flatMap {
            case None                                 => refuse(Status.Unauthorized, "Sign in first.")
            case Some(who) if !who.role.atLeast(role) =>
              refused(request, Some(who), s"needs ${role.text}") *>
                refuse(Status.Forbidden, s"Your role (${who.role.text}) does not allow this. Ask an admin.")
            case Some(who) =>
              Accounts.mustChange(who.userId).transact(xa).flatMap {
                case true if !Access.duringChange(request.method, path) =>
                  refuse(Status.Forbidden, "Change your one-time password first, on the sign-in page.")
                case _ => pass(api, request.withAttribute(Identity.key, who))
              }
          }

  /** Deny by default for `/api`. Anything else is left for the static pages. */
  def protect(api: HttpRoutes[IO]): HttpRoutes[IO] = HttpRoutes[IO] { request =>
    // decoded, as the route patterns compare them
    val path = request.pathInfo.segments.map(_.decoded()).toList
    if path.headOption.contains("api") then OptionT.liftF(guarded(check(api, request, path)))
    else OptionT.none[IO, Response[IO]]
  }
