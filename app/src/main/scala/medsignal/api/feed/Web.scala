package medsignal.api.feed

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration

import scala.concurrent.duration.*
import scala.jdk.OptionConverters.*

import cats.effect.IO

/** An HTTP answer. `next` is the address of the next page, from the `Link` header. */
final case class Reply(status: Int, body: String, next: Option[String] = None)

/** Fetches FDA pages: a pause before every call, a time limit on each, and retries with a doubling pause for
  * 429, 5xx and failed connections.
  */
final class Web(
    send: String => IO[Reply],
    gap: FiniteDuration = 300.millis,
    retries: Int = 3,
    firstWait: FiniteDuration = 1.second
):

  /** The answer whatever its status, after the retries. Errors never carry the address: it may hold a key. */
  def get(url: String): IO[Reply] =
    def attempt(left: Int, wait: FiniteDuration): IO[Reply] =
      (IO.sleep(gap) *> send(url)).attempt.flatMap {
        case Right(r) if (r.status == 429 || r.status >= 500) && left > 0 =>
          IO.sleep(wait) *> attempt(left - 1, wait * 2)
        case Left(_: java.io.IOException) if left > 0 => IO.sleep(wait) *> attempt(left - 1, wait * 2)
        case Right(r)                                 => IO.pure(r)
        case Left(e)                                  =>
          IO.raiseError(new RuntimeException(s"could not reach the server (${e.getClass.getSimpleName})"))
      }
    attempt(retries, firstWait)

object Web:

  private val NextLink = "<([^>]+)>\\s*;\\s*rel=\"next\"".r

  def nextOf(link: String): Option[String] = NextLink.findFirstMatchIn(link).map(_.group(1))

  private lazy val client = HttpClient
    .newBuilder()
    .connectTimeout(Duration.ofSeconds(20))
    .followRedirects(HttpClient.Redirect.NORMAL)
    .build()

  private def send(url: String): IO[Reply] = IO.interruptible {
    val request = HttpRequest
      .newBuilder(URI.create(url))
      .timeout(Duration.ofSeconds(60))
      .header("User-Agent", "medsignal-recall-feed")
      .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    Reply(response.statusCode, response.body, response.headers.firstValue("link").toScala.flatMap(nextOf))
  }

  val live: Web = new Web(send)
