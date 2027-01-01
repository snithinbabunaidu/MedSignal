package medsignal.api.auth

import java.util.Locale

import org.http4s.Method

/** Who may call what, and which writes come from another site. Pure. `path` is the decoded segments. */
object Access:

  private def reads(method: Method): Boolean = method == Method.GET || method == Method.HEAD

  def writes(method: Method): Boolean = !reads(method)

  /** True when the request leaves a record under the person's name. A package check does, though it reads. */
  def records(method: Method, path: List[String]): Boolean = writes(method) || path == List("api", "check")

  /** The role a request needs, or `None` when it needs no session. Anything not listed here is refused to a
    * viewer unless it only reads.
    */
  def need(method: Method, path: List[String]): Option[Role] =
    path match
      case List("api", "ready") if reads(method)                                  => None
      case List("api", "auth", "setup") if reads(method) || method == Method.POST => None
      case List("api", "auth", "login") if method == Method.POST                  => None
      case "api" :: "users" :: _                                                  => Some(Role.Admin)
      case "api" :: "audit" :: _                                                  => Some(Role.Admin)
      case "api" :: "alert-settings" :: _                                         => Some(Role.Admin)
      case _ if reads(method)                                                     => Some(Role.Viewer)
      case List("api", "auth", "logout" | "password") if method == Method.POST    => Some(Role.Viewer)
      case List("api", "pulls", _, "confirm") if method == Method.POST            => Some(Role.Viewer)
      case _                                                                      => Some(Role.Pharmacist)

  /** What someone holding a one-time password may still do. */
  def duringChange(method: Method, path: List[String]): Boolean =
    path match
      case List("api", "auth", "me")                  => reads(method)
      case List("api", "auth", "password" | "logout") => method == Method.POST
      case _                                          => false

  /** True when a browser says a write started on another site. `Sec-Fetch-Site` is set by the browser itself
    * and wins; without it `Origin` must name this host. A client that sends neither is not a browser, and
    * holds no cookie it did not get by signing in.
    */
  def crossSite(secFetchSite: Option[String], origin: Option[String], host: Option[String]): Boolean =
    secFetchSite match
      case Some(site) => !Set("same-origin", "none").contains(site.toLowerCase(Locale.ROOT))
      case None       =>
        origin.exists { value =>
          val authority = value.split("://", 2) match
            case Array("http" | "https", rest) => Some(rest.toLowerCase(Locale.ROOT))
            case _                             => None
          authority.isEmpty || authority != host.map(_.toLowerCase(Locale.ROOT))
        }
