package medsignal.api

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
import com.comcast.ip4s.{Port, ipv4}
import doobie.implicits.*
import medsignal.api.web.StaticRoutes
import org.http4s.ember.server.EmberServerBuilder

/** `sbt app/run`: serves the API and the pages on `medsignal.app.port` (default 8080). */
object Main extends IOApp:

  def run(args: List[String]): IO[ExitCode] =
    val config = AppConfig.load()
    val xa = Database.transactor(config)
    for
      _ <- Database.ensureTriageTable.transact(xa)
      _ <- medsignal.api.site.SiteRoutes.ensureTables.transact(xa)
      _ <- medsignal.api.recall.CaseRoutes.ensureTables.transact(xa)
      port <- IO.fromOption(Port.fromInt(config.port))(
        new IllegalArgumentException(s"bad port ${config.port}")
      )
      _ <- (Database.keepOpen(config) *> EmberServerBuilder
        .default[IO]
        .withHost(ipv4"0.0.0.0")
        .withPort(port)
        .withHttpApp((Routes.api(xa) <+> StaticRoutes.routes).orNotFound)
        .build)
        .evalTap(server => IO.println(s"medsignal app on ${server.address}, database ${config.url}"))
        .useForever
    yield ExitCode.Success
