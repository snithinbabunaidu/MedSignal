package medsignal.api.auth

import java.time.{Clock, LocalDateTime}
import java.util.Base64

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.{AppConfig, Database}

/** Gets back into a site whose admins cannot sign in. Run on the server, with the same settings as the app:
  *
  * `sbt "app/runMain medsignal.api.auth.ResetAdmin <username>"`
  *
  * Makes that account an enabled admin (adding it if new) with a one-time password, printed here and nowhere
  * else, that must be changed at the next sign-in. A running app keeps its failed-attempt counts: if the
  * account is held back, wait 15 minutes or restart the app.
  */
object ResetAdmin:

  /** The one-time password, or why nothing was changed. */
  def reset(
      xa: Transactor[IO],
      username: String,
      iterations: Int = Passwords.Iterations,
      clock: Clock = Clock.systemUTC()
  ): IO[Either[String, String]] =
    Accounts.check(username, None) match
      case Left(problem)    => IO.pure(Left(problem))
      case Right((user, _)) =>
        for
          password <- IO(Base64.getUrlEncoder.withoutPadding.encodeToString(Passwords.randomBytes(18)))
          stored <- IO.blocking(Passwords.hash(password, iterations))
          _ <- apply(user, stored, clock).transact(xa)
        yield Right(password)

  private def apply(username: String, password: StoredPassword, clock: Clock): ConnectionIO[Unit] =
    for
      at <- FC.delay(LocalDateTime.now(clock))
      found <- Accounts.credentials(username)
      userId <- found match
        case Some((user, _)) => user.userId.pure[ConnectionIO]
        case None            =>
          // the display name must be unused: someone else may be called like this username
          Accounts.nameUsed(username).flatMap { used =>
            val name = if used then s"$username (recovery)" else username
            Accounts.create(username, name, Role.Admin, password, at).map(_.userId)
          }
      _ <- Accounts.recover(userId, password)
      _ <- Accounts.closeSessions(userId)
      _ <- Audit.record("admin_reset", None, Some(username), Some("from the command line"), clock)
    yield ()

  private def run(args: List[String]): IO[Boolean] =
    args match
      case List(username) =>
        val xa = Database.transactor(AppConfig.load())
        Accounts.ensureTables.transact(xa) *> reset(xa, username).flatMap {
          case Left(problem)   => IO.println(problem).as(false)
          case Right(password) =>
            IO.println(
              s"Admin '${Accounts.normalise(username)}' is ready. One-time password (shown once): $password"
            ) *> IO.println("Sign in with it and choose a new password.").as(true)
        }
      case _ => IO.println("Usage: medsignal.api.auth.ResetAdmin <username>").as(false)

  /** `IArray`, not `Array`, on purpose: the JVM sees the usual `main(String[])`, so `runMain` and `java`
    * work, while sbt does not list it. With a second listed main, `sbt app/run` stops to ask which one.
    */
  def main(args: IArray[String]): Unit =
    if !run(args.toList).unsafeRunSync() then sys.exit(1)
