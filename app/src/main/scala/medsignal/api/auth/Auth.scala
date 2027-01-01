package medsignal.api.auth

import java.time.Clock

import cats.effect.IO
import doobie.ConnectionIO
import doobie.Transactor
import medsignal.api.RouteGroup
import org.http4s.HttpRoutes

/** Sign-in, roles and accounts. The work is in [[SignIn]]. */
object Auth extends RouteGroup:

  val ensureTables: ConnectionIO[Unit] = Accounts.ensureTables

  // shared by the routes and the guard, so that there is one count of failed attempts
  private val throttle = Throttle.create()
  private lazy val settings = AuthSettings.load()

  private def signIn(xa: Transactor[IO]): SignIn = new SignIn(xa, settings, Clock.systemUTC(), throttle)

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = signIn(xa).routes

  /** Wraps every `/api` route: refuses who may not pass, puts `Identity` on the rest. */
  def protect(xa: Transactor[IO])(api: HttpRoutes[IO]): HttpRoutes[IO] = signIn(xa).protect(api)
