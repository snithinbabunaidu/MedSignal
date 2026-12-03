package medsignal.download

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import scala.annotation.tailrec
import scala.util.{Failure, Success, Try}

trait Http:
  def get(url: String): Either[String, Array[Byte]]

object Http:

  val notFound = "HTTP 404"

  /** The answer to one attempt: the status and body. */
  type Send = String => Try[(Int, Array[Byte])]

  /** At most `requestsPerSecond`; 429, 5xx and failed connections are retried with a doubling pause. */
  def apply(requestsPerSecond: Int): Http =
    val client = HttpClient
      .newBuilder()
      .connectTimeout(Duration.ofSeconds(30))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build()
    val gap = 1_000_000_000L / requestsPerSecond
    val next = new AtomicLong(System.nanoTime)
    retrying(
      url =>
        throttle(next, gap)
        val request = HttpRequest
          .newBuilder(URI.create(url))
          .timeout(Duration.ofSeconds(90))
          .header("User-Agent", "medsignal-course-project")
          .build()
        Try(client.send(request, HttpResponse.BodyHandlers.ofByteArray())).map(r => (r.statusCode, r.body))
      ,
      Thread.sleep(_)
    )

  private def throttle(next: AtomicLong, gap: Long): Unit =
    val now = System.nanoTime
    val slot = next.getAndUpdate(n => math.max(n, now) + gap)
    val start = math.max(slot, now)
    if start > now then Thread.sleep((start - now) / 1_000_000, ((start - now) % 1_000_000).toInt)

  def retrying(send: Send, pause: Long => Unit, attempts: Int = 5, firstPause: Long = 1000): Http = url =>
    @tailrec def attempt(left: Int, wait: Long): Either[String, Array[Byte]] =
      val (message, again) = send(url) match
        case Success((200, body))            => (Right(body), false)
        case Success((404, _))               => (Left(s"$notFound $url"), false)
        case Success((status, _))            => (Left(s"HTTP $status $url"), status == 429 || status >= 500)
        case Failure(e: java.io.IOException) => (Left(s"$e $url"), true)
        case Failure(e)                      => (Left(s"$e $url"), false)
      if again && left > 1 then
        pause(wait)
        attempt(left - 1, wait * 2)
      else message
    attempt(attempts, firstPause)
