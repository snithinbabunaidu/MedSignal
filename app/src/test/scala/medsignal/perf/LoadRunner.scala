package medsignal.perf

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import java.util.concurrent.Executors

import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.Duration as ScalaDuration
import scala.util.Try

/** One timed request; `status` is -1 when no response came back. */
final case class Timing(label: String, path: String, status: Int, millis: Long)

/** Sends GET requests and times each one, body transfer included. */
object LoadRunner:

  def client(): HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

  def get(client: HttpClient, base: String, label: String, path: String): Timing =
    val request =
      HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60)).GET().build()
    val start = System.nanoTime()
    val status = Try(client.send(request, HttpResponse.BodyHandlers.ofByteArray()).statusCode()).getOrElse(-1)
    Timing(label, path, status, (System.nanoTime() - start) / 1000000L)

  /** The body of one request, for discovery. */
  def body(client: HttpClient, base: String, path: String): String =
    val request =
      HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60)).GET().build()
    client.send(request, HttpResponse.BodyHandlers.ofString()).body()

  /** Runs `(label, path)` requests on `concurrency` threads; 1 means one after another, in order. */
  def run(base: String, requests: Vector[(String, String)], concurrency: Int): Vector[Timing] =
    val http = client()
    if concurrency <= 1 then requests.map((label, path) => get(http, base, label, path))
    else
      val pool = Executors.newFixedThreadPool(concurrency)
      given ExecutionContext = ExecutionContext.fromExecutorService(pool)
      try
        val all = Future.traverse(requests)((label, path) => Future(get(http, base, label, path)))
        Await.result(all, ScalaDuration.Inf)
      finally pool.shutdown()
