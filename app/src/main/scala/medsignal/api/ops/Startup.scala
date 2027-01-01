package medsignal.api.ops

import java.sql.{DriverManager, SQLException}

import scala.concurrent.duration.*

import cats.effect.IO
import medsignal.api.{AppConfig, Database}
import org.slf4j.LoggerFactory

/** What happens before the app can serve: wait for the database, and say plainly why a start failed. */
object Startup:

  private val log = LoggerFactory.getLogger(getClass)

  /** The database could not be used; the message is meant for the person installing the app. */
  final class Unreachable(message: String, cause: Throwable) extends RuntimeException(message, cause)

  /** Opens one connection and closes it. */
  def connect(config: AppConfig): IO[Unit] =
    IO.blocking {
      Class.forName(Database.driverFor(config.url))
      DriverManager.getConnection(config.url, config.user, config.password).close()
    }

  /** A refused user or password (SQLSTATE class 28) does not get better by waiting. */
  def wrongPassword(e: Throwable): Boolean = e match
    case s: SQLException => Option(s.getSQLState).exists(_.startsWith("28"))
    case _               => false

  /** Runs `attempt` up to `tries` times, `pause` apart, until it succeeds. */
  def waitFor(attempt: IO[Unit], tries: Int, pause: FiniteDuration): IO[Unit] =
    attempt.handleErrorWith { e =>
      if wrongPassword(e) then
        IO.raiseError(new Unreachable("the database refused the user name or password", e))
      else if tries <= 1 then IO.raiseError(new Unreachable(s"the database did not answer: ${reason(e)}", e))
      else
        IO(log.warn(s"database not ready, ${tries - 1} more tries: ${reason(e)}")) *>
          IO.sleep(pause) *> waitFor(attempt, tries - 1, pause)
    }

  /** A JDBC address without any password written in it. */
  def redacted(url: String): String =
    url.replaceAll("(?i)(password=)[^&;]*", "$1***").replaceAll("//[^/@]*@", "//***@")

  private def reason(e: Throwable): String =
    redacted(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  /** The lines printed when the app cannot start. */
  def failure(url: String, e: Throwable): String =
    s"""MedSignal could not start: ${reason(e)}
       |Database: ${redacted(url)}
       |Check that the database is running, and MEDSIGNAL_SERVING_URL, _USER and _PASSWORD.
       |See docs/hospital/install.md. The full error is in the log above.""".stripMargin
