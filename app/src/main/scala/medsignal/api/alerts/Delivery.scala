package medsignal.api.alerts

import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.{InetAddress, URI}
import java.time.Duration

import scala.util.Try

import cats.effect.IO
import io.circe.Json

/** Which outgoing addresses are allowed. The webhook address is a secret: no reason given here repeats it. */
object Ssrf:

  /** True for an address on the public internet. Anything local, private or reserved is not. */
  def public(address: InetAddress): Boolean =
    val b = address.getAddress.map(_ & 0xff)
    if b.length == 4 then
      val (x, y) = (b(0), b(1))
      !(x == 0 || x == 10 || x == 127 || x >= 224 ||
        (x == 100 && y >= 64 && y <= 127) ||
        (x == 169 && y == 254) ||
        (x == 172 && y >= 16 && y <= 31) ||
        (x == 192 && (y == 168 || (y == 0 && (b(2) == 0 || b(2) == 2)))) ||
        (x == 198 && (y == 18 || y == 19 || (y == 51 && b(2) == 100))) ||
        (x == 203 && y == 0 && b(2) == 113))
    else
      // only global unicast (2000::/3), without the ranges that carry an IPv4 address or are for examples
      val first = (b(0) << 8) | b(1)
      val second = (b(2) << 8) | b(3)
      (b(0) & 0xe0) == 0x20 && first != 0x2002 && !(first == 0x2001 && (second == 0 || second == 0x0db8))

  private def resolveHost(host: String): List[InetAddress] = InetAddress.getAllByName(host).toList

  /** The address as a URI, or why it may not be used. Every address the host resolves to must be public. The
    * JVM keeps a lookup for a short while, so the connection that follows uses the same addresses.
    */
  def check(url: String, resolve: String => List[InetAddress] = resolveHost): Either[String, URI] =
    Try(new URI(url)).toOption.filter(u => u.getHost != null).toRight("not a web address").flatMap { uri =>
      if !"https".equalsIgnoreCase(uri.getScheme) then Left("the address must start with https://")
      else if uri.getUserInfo != null then Left("the address must not contain a user name or password")
      else
        Try(resolve(uri.getHost.stripPrefix("[").stripSuffix("]"))).toOption.filter(_.nonEmpty) match
          case None                                => Left("the host name cannot be found")
          case Some(found) if found.forall(public) => Right(uri)
          case Some(_)                             => Left("the host is on a local or private network")
    }

/** Posts JSON to a webhook. `allow` is replaced only by tests, which use a server of their own. */
final class Sender(allow: String => Either[String, URI] = Ssrf.check(_)):

  private lazy val client = HttpClient
    .newBuilder()
    .followRedirects(HttpClient.Redirect.NEVER)
    .connectTimeout(Duration.ofSeconds(5))
    .build()

  def check(url: String): IO[Either[String, URI]] = IO.blocking(allow(url))

  /** Left is a short reason that never holds the address. */
  def send(url: String, body: Json): IO[Either[String, Unit]] =
    check(url).flatMap {
      case Left(reason) => IO.pure(Left(reason))
      case Right(uri)   =>
        IO.blocking {
          val request = HttpRequest
            .newBuilder(uri)
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.noSpaces))
            .build()
          client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode
        }.map(code => if code / 100 == 2 then Right(()) else Left(s"the server answered $code"))
          .handleError(e => Left(s"no answer (${e.getClass.getSimpleName})"))
    }

/** What one message says about one alert. Only public recall facts: no site data, no patient data. */
final case class Line(
    classification: String,
    drug: String,
    recallNumber: Option[String],
    answer: Option[String],
    dueAt: String,
    link: Option[String]
)

/** The message bodies each kind of webhook expects. */
object Payloads:

  val Teams = "teams"
  val Slack = "slack"
  val Generic = "generic"
  val Kinds: List[String] = List(Teams, Slack, Generic)

  /** A summary lists this many alerts and counts the rest. */
  val MaxLines = 10

  def answerText(answer: Option[String]): String = answer match
    case Some("affected")    => "affected"
    case Some("cannot_tell") => "cannot tell"
    case Some("no_match")    => "no match found"
    case _                   => "not checked against your stock"

  /** Characters that would make a link or a mention of recall text are taken out. */
  private def plain(text: String): String =
    text.replaceAll("[\\[\\]<>*_`|]", " ").replaceAll("\\s+", " ").trim

  private def text(line: Line): String =
    List(
      Some(line.classification),
      Some(plain(line.drug)),
      line.recallNumber,
      Some(answerText(line.answer)),
      Some(s"acknowledge by ${line.dueAt.replace('T', ' ').take(16)} UTC"),
      line.link
    ).flatten.mkString(" · ")

  def lines(heading: String, alerts: List[Line]): List[String] =
    val more = alerts.size - MaxLines
    heading :: alerts.take(MaxLines).map(text) ++
      Option.when(more > 0)(s"and $more more: see the Alerts page")

  def body(kind: String, heading: String, escalation: Boolean, alerts: List[Line]): Json =
    val all = lines(heading, alerts)
    def str(s: String) = Json.fromString(s)
    def opt(s: Option[String]) = s.fold(Json.Null)(str)
    kind match
      case Teams =>
        val blocks = all.map(l => Json.obj("type" -> str("TextBlock"), "text" -> str(l), "wrap" -> Json.True))
        val card = Json.obj(
          "$schema" -> str("http://adaptivecards.io/schemas/adaptive-card.json"),
          "type" -> str("AdaptiveCard"),
          "version" -> str("1.4"),
          "body" -> Json.arr(blocks*)
        )
        Json.obj(
          "type" -> str("message"),
          "attachments" -> Json.arr(
            Json.obj("contentType" -> str("application/vnd.microsoft.card.adaptive"), "content" -> card)
          )
        )
      case Slack =>
        val escaped = all.mkString("\n").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        Json.obj("text" -> str(escaped))
      case _ =>
        Json.obj(
          "type" -> str("medsignal.alert"),
          "escalation" -> Json.fromBoolean(escalation),
          "text" -> str(all.mkString("\n")),
          "alerts" -> Json.arr(alerts.map { a =>
            Json.obj(
              "classification" -> str(a.classification),
              "drug" -> str(a.drug),
              "recallNumber" -> opt(a.recallNumber),
              "answer" -> opt(a.answer),
              "dueAt" -> str(a.dueAt),
              "link" -> opt(a.link)
            )
          }*)
        )
