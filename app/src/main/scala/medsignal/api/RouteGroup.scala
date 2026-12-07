package medsignal.api

import cats.effect.IO
import doobie.Transactor
import org.http4s.HttpRoutes

/** One group of endpoints, in its own file. */
trait RouteGroup:
  def routes(xa: Transactor[IO]): HttpRoutes[IO]
