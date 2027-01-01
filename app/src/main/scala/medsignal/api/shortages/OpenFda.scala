package medsignal.api.shortages

import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.Duration as JDuration

import scala.concurrent.duration.*

import cats.effect.IO

/** One answer of openFDA. */
final case class Reply(status: Int, body: String, retryAfter: Option[FiniteDuration] = None)

/** One GET of openFDA, so that tests can answer from recorded files. `path` is like `/drug/ndc.json`. */
trait OpenFda:
  def get(path: String, params: List[(String, String)]): IO[Reply]

object OpenFda:

  val Base = "https://api.fda.gov"

  private def encode(text: String): String = URLEncoder.encode(text, StandardCharsets.UTF_8)

  def url(path: String, params: List[(String, String)]): String =
    Base + path + params.map((k, v) => s"${encode(k)}=${encode(v)}").mkString("?", "&", "")

  /** The real openFDA. The key, when there is one, is added here only, so it never shows in a message. */
  def live(apiKey: Option[String] = sys.env.get("OPENFDA_API_KEY").map(_.trim).filter(_.nonEmpty)): OpenFda =
    new OpenFda:
      private lazy val client = HttpClient.newBuilder().connectTimeout(JDuration.ofSeconds(10)).build()

      def get(path: String, params: List[(String, String)]): IO[Reply] =
        val request = IO {
          HttpRequest
            .newBuilder(URI.create(url(path, params ++ apiKey.map("api_key" -> _))))
            .timeout(JDuration.ofSeconds(30))
            .header("User-Agent", "MedSignal")
            .header("Accept", "application/json")
            .build()
        }
        request.flatMap { r =>
          IO.fromCompletableFuture(IO(client.sendAsync(r, HttpResponse.BodyHandlers.ofString())))
            .map { response =>
              val wait = response.headers().firstValue("Retry-After")
              Reply(
                response.statusCode(),
                response.body(),
                Option.when(wait.isPresent)(wait.get).flatMap(_.toIntOption).map(_.seconds)
              )
            }
        }

  /** Tries again after a rate limit, a server error or a broken connection, waiting longer each time. */
  def retrying(
      openFda: OpenFda,
      path: String,
      params: List[(String, String)],
      attempts: Int = 4,
      pause: FiniteDuration = 2.seconds
  ): IO[Reply] =
    def again(wait: FiniteDuration) =
      IO.sleep(wait.min(1.minute)) *> retrying(openFda, path, params, attempts - 1, pause * 2)
    openFda.get(path, params).attempt.flatMap {
      case Right(r) if (r.status == 429 || r.status >= 500) && attempts > 1 =>
        again(r.retryAfter.getOrElse(pause))
      case Right(r)                => IO.pure(r)
      case Left(_) if attempts > 1 => again(pause)
      case Left(e)                 =>
        IO.raiseError(new RuntimeException(s"openFDA cannot be reached (${e.getClass.getSimpleName})"))
    }
