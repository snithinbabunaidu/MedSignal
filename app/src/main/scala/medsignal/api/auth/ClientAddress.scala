package medsignal.api.auth

import com.comcast.ip4s.{IpAddress, Ipv6Address}
import org.http4s.Request
import org.typelevel.ci.CIString

/** Where a request comes from.
  *
  * By default this is the address of the TCP connection, and `X-Forwarded-For` is ignored, because any client
  * can write that header. Behind a reverse proxy every connection then comes from the proxy: all users share
  * one address for the sign-in limits. So set `MEDSIGNAL_TRUST_PROXY=true` there, and only there: the address
  * is then the last entry of `X-Forwarded-For`, the one the proxy itself added. Earlier entries are the
  * client's claims and are never read.
  */
object ClientAddress:

  private val Forwarded = CIString("X-Forwarded-For")

  private def lastHop[F[_]](request: Request[F]): Option[IpAddress] =
    request.headers
      .get(Forwarded)
      .flatMap(_.last.value.split(',').lastOption)
      .flatMap(value => IpAddress.fromString(value.trim))

  def of[F[_]](request: Request[F], trustProxy: Boolean): Option[IpAddress] =
    Option.when(trustProxy)(lastHop(request)).flatten.orElse(request.remoteAddr)

  /** What failures are counted against. An IPv6 client holds a whole /64, so that is one address. */
  def key[F[_]](request: Request[F], trustProxy: Boolean): String =
    of(request, trustProxy).fold("unknown") {
      case v6: Ipv6Address => v6.masked(Ipv6Address.mask(64)).toString
      case v4              => v4.toString
    }

  /** Whether the person is on the server itself. A request that says it was forwarded does not count unless
    * the proxy is trusted. A proxy that adds no header cannot be told apart: set `MEDSIGNAL_SETUP_CODE` then.
    */
  def local[F[_]](request: Request[F], trustProxy: Boolean): Boolean =
    val forwarded =
      request.headers.get(Forwarded).isDefined || request.headers.get(CIString("Forwarded")).isDefined
    val believable = !forwarded || (trustProxy && lastHop(request).isDefined)
    believable && of(request, trustProxy).exists(_.toInetAddress.isLoopbackAddress)
