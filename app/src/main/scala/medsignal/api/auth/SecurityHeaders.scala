package medsignal.api.auth

import cats.effect.IO
import org.http4s.{Header, HttpApp}
import org.typelevel.ci.CIString

/** Browser protections for every response. Put it around the whole app: `SecurityHeaders(httpApp)`. */
object SecurityHeaders:

  /** Scripts, styles, pictures and requests come from this server only; no inline script. Two exceptions:
    * `style` attributes (the chart pages set widths and colours with them) and the one inert inline handler
    * `onsubmit="return false"` of the filter forms, allowed by its hash.
    */
  val Csp: String = List(
    "default-src 'self'",
    "script-src 'self'",
    "script-src-attr 'unsafe-hashes' 'sha256-GZIcz60Uwd6wT3vaYke/atSr53TehbYAPepOa3d03Vw='",
    "style-src 'self'",
    "style-src-attr 'unsafe-inline'",
    "img-src 'self' data: blob:",
    "media-src 'self' blob:",
    "object-src 'none'",
    "base-uri 'none'",
    "form-action 'self'",
    "frame-ancestors 'none'"
  ).mkString("; ")

  private val Always: List[(String, String)] = List(
    "Content-Security-Policy" -> Csp,
    "X-Content-Type-Options" -> "nosniff",
    "X-Frame-Options" -> "DENY",
    // not "no-referrer": that makes browsers send `Origin: null` on our own writes
    "Referrer-Policy" -> "same-origin",
    // the scan page uses the camera
    "Permissions-Policy" -> "camera=(self), microphone=(), geolocation=(), payment=(), usb=()"
  )

  def apply(app: HttpApp[IO]): HttpApp[IO] = HttpApp[IO] { request =>
    val api = request.pathInfo.segments.headOption.exists(_.decoded() == "api")
    val headers = if api then Always :+ ("Cache-Control" -> "no-store") else Always
    app.run(request).map { response =>
      headers.foldLeft(response) { case (r, (name, value)) =>
        r.putHeaders(Header.Raw(CIString(name), value))
      }
    }
  }
