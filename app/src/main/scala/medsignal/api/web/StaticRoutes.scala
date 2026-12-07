package medsignal.api.web

import cats.effect.IO
import org.http4s.{HttpRoutes, StaticFile}
import org.http4s.dsl.io.*
import org.http4s.server.staticcontent.resourceServiceBuilder

/** The pages of classpath folder `web/` (task A3). `/` is `index.html`. */
object StaticRoutes:

  private val files: HttpRoutes[IO] = resourceServiceBuilder[IO]("/web").toRoutes

  private val index: HttpRoutes[IO] = HttpRoutes.of[IO] { case request @ GET -> Root =>
    StaticFile.fromResource("/web/index.html", Some(request)).getOrElseF(NotFound())
  }

  val routes: HttpRoutes[IO] = index <+> files

  extension (a: HttpRoutes[IO])
    private def <+>(b: HttpRoutes[IO]): HttpRoutes[IO] =
      cats.syntax.all.toSemigroupKOps(a) <+> b
