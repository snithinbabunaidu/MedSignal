package medsignal.api.ops

import cats.effect.IO
import fs2.{Pull, Stream}
import medsignal.api.Respond
import org.http4s.{HttpApp, Response, Status}

/** Stops a request body that is too large before it fills the memory. Files may be larger than the rest. */
object BodyLimit:

  /** Above the longest file the upload routes accept, written as JSON. */
  val Files: Long = 42L * 1000 * 1000
  val Other: Long = 256L * 1024

  private object TooLarge extends RuntimeException("the request body is too large")

  def of(path: List[String]): Long = path match
    case "api" :: ("purchases" | "site") :: _ => Files
    case _                                    => Other

  private def cut(body: Stream[IO, Byte], limit: Long, over: IO[Unit]): Stream[IO, Byte] =
    def go(rest: Stream[IO, Byte], left: Long): Pull[IO, Byte, Unit] = rest.pull.uncons.flatMap {
      case Some((chunk, _)) if chunk.size > left => Pull.eval(over) >> Pull.raiseError[IO](TooLarge)
      case Some((chunk, more))                   => Pull.output(chunk) >> go(more, left - chunk.size)
      case None                                  => Pull.done
    }
    go(body, limit).stream

  private val refuse: IO[Response[IO]] =
    Respond.error(Status.PayloadTooLarge, "The request is too large. Send a shorter file.")

  def apply(app: HttpApp[IO]): HttpApp[IO] = HttpApp[IO] { request =>
    val limit = of(request.pathInfo.segments.map(_.decoded()).toList)
    if request.contentLength.exists(_ > limit) then refuse
    else
      // a body may also come without its length, and then only reading it tells
      IO.ref(false).flatMap { over =>
        app.run(request.withBodyStream(cut(request.body, limit, over.set(true)))).attempt.flatMap { answer =>
          over.get.flatMap(if _ then refuse else IO.fromEither(answer))
        }
      }
  }
