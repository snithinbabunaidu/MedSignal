package medsignal.api

import scala.concurrent.duration.*

import cats.effect.{ExitCode, IO, IOApp, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.{Host, Port}
import doobie.implicits.*
import medsignal.api.auth.{Auth, SecurityHeaders}
import medsignal.api.jobs.Jobs
import medsignal.api.ops.{AppendOnly, BodyLimit, Ready, Startup}
import medsignal.api.web.StaticRoutes
import org.http4s.ember.server.EmberServerBuilder
import org.slf4j.LoggerFactory

/** `sbt app/run`: serves the API and the pages on `medsignal.app.port` (default 8080). It waits for the
  * database, then creates its tables. A stop signal ends the jobs, then the server, then the pool.
  *
  * `MEDSIGNAL_APP_HOST` is the address it listens on (default every address; behind a proxy on the same
  * machine use 127.0.0.1). `MEDSIGNAL_DB_WAIT_TRIES` is how often the database is tried at start.
  */
object Main extends IOApp:

  private val log = LoggerFactory.getLogger(getClass)

  def run(args: List[String]): IO[ExitCode] =
    val config = AppConfig.load()
    serving(config, sys.env).useForever
      .as(ExitCode.Success)
      .handleErrorWith { e =>
        IO(log.error("start failed", e)) *>
          IO.consoleForIO.errorln(Startup.failure(config.url, e)).as(ExitCode.Error)
      }

  /** Everything the running app holds; released in the reverse order. */
  private def serving(config: AppConfig, env: Map[String, String]): Resource[IO, Unit] =
    def setting(name: String): Option[String] = env.get(name).map(_.trim).filter(_.nonEmpty)
    val hostName = setting("MEDSIGNAL_APP_HOST").getOrElse("0.0.0.0")
    val tries = setting("MEDSIGNAL_DB_WAIT_TRIES").flatMap(_.toIntOption).getOrElse(30)
    for
      port <- Resource.eval(
        IO.fromOption(Port.fromInt(config.port))(new IllegalArgumentException(s"bad port ${config.port}"))
      )
      host <- Resource.eval(
        IO.fromOption(Host.fromString(hostName))(new IllegalArgumentException(s"bad host $hostName"))
      )
      _ <- Resource.eval(Startup.waitFor(Startup.connect(config), tries, 2.seconds))
      _ <- Database.keepOpen(config)
      xa <- Database.pool(config)
      _ <- Resource.eval(Routes.ensureTables.transact(xa))
      guarded <- Resource.eval(AppendOnly.install(config.url).transact(xa))
      expected <- Resource.eval(Ready.expectedTables.transact(xa))
      // `/api/ready` is in front of sign-in: a health check has no session
      app = SecurityHeaders(
        BodyLimit(
          (Ready.routes(xa, expected) <+> Auth.protect(xa)(Routes.api(xa)) <+> StaticRoutes.routes).orNotFound
        )
      )
      server <- EmberServerBuilder
        .default[IO]
        .withHost(host)
        .withPort(port)
        .withHttpApp(app)
        .withShutdownTimeout(10.seconds)
        .build
      _ <- if config.jobs then Jobs.running(xa) else Resource.unit
      _ <- Resource.eval(
        IO.println(s"medsignal app on ${server.address}, database ${Startup.redacted(config.url)}") *>
          IO.println(AppendOnly.summary(config.url, guarded))
      )
    yield ()
