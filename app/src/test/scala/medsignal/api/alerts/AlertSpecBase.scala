package medsignal.api.alerts

import java.net.{InetSocketAddress, URI}
import java.time.{Clock, Instant, LocalDate, ZoneOffset}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import doobie.implicits.*
import io.circe.Json
import io.circe.syntax.*
import medsignal.api.ApiSpecBase
import medsignal.api.impact.Answer
import medsignal.api.purchases.SiteRecall
import medsignal.api.recall.CaseRoutes
import org.http4s.circe.*
import org.http4s.{Method, Request, Status, Uri}

/** Made-up recalls, a clock that can be set and a web server of the test's own. */
abstract class AlertSpecBase extends ApiSpecBase:

  publishRecalls()
  CaseRoutes.ensureTables.transact(xa).unsafeRunSync()
  AlertRoutes.ensureTables.transact(xa).unsafeRunSync()

  val Start: Instant = Instant.parse("2027-01-01T08:00:00Z")

  def clockAt(hours: Double): Clock =
    Clock.fixed(Start.plusSeconds((hours * 3600).toLong), ZoneOffset.UTC)

  def recall(
      number: String,
      classification: String = "Class I",
      answer: Answer = Answer.CannotTell,
      daysAgo: Int = 1
  ): SiteRecall =
    SiteRecall(
      number,
      classification,
      "Ongoing",
      Some("Acme"),
      Some("Particles"),
      Some(s"Drug $number 5 mg"),
      LocalDate.of(2027, 1, 1).minusDays(daysAgo),
      None,
      answer,
      "This product is recalled.",
      None,
      Nil
    )

  /** Local addresses are refused in the app; tests allow their own server. */
  val allowAll: Sender = new Sender(url => Right(URI.create(url)))

  def run(recalls: List[SiteRecall], hours: Double = 0, sender: Sender = allowAll): String =
    AlertJob
      .runWith(xa, doobie.FC.pure(recalls), clockAt(hours), sender, Some("https://med.example.org"))
      .unsafeRunSync()

  def reset(): Unit =
    List(
      "alert",
      "alert_event",
      "alert_recall",
      "alert_cleared",
      "alert_evidence",
      "recall_seen",
      "alert_setting",
      "recall_notice",
      "recall_case_event"
    )
      .foreach(t => sql(s"DELETE FROM $t"))

  def send(method: Method, path: String, body: Json = Json.Null, hours: Double = 0): (Status, Json) =
    val routes = AlertRoutes.routes(xa, clockAt(hours), allowAll, None).orNotFound
    val request = Request[IO](method, Uri.unsafeFromString(path))
    val response =
      routes.run(if body.isNull then request else request.withEntity(body)).unsafeRunSync()
    (response.status, response.as[Json].unsafeRunSync())

  def list(state: String = "open", hours: Double = 0): List[AlertView] =
    as[List[AlertView]](send(Method.GET, s"/api/alerts?state=$state", hours = hours)._2)

  def settings(
      webhook: Option[String],
      kind: String = "generic",
      escalation: Option[String] = None,
      minimum: String = "Class III",
      hours: Double = -1
  ): (Status, Json) =
    send(
      Method.POST,
      "/api/alert-settings",
      SettingsRequest(webhook, kind, escalation, 4, 24, 72, minimum, Some("boss")).asJson,
      hours
    )

  /** Runs `test` with a server on this machine that answers `status` and keeps what it is sent. */
  def withServer(test: (String, () => List[(String, Json)], AtomicInteger) => Unit): Unit =
    val got = new AtomicReference(List.empty[(String, Json)])
    val status = new AtomicInteger(200)
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (exchange: HttpExchange) =>
        val text = new String(exchange.getRequestBody.readAllBytes(), "UTF-8")
        val body = io.circe.parser.parse(text).getOrElse(Json.Null)
        got.updateAndGet(_ :+ (exchange.getRequestURI.getPath -> body))
        exchange.sendResponseHeaders(status.get, -1)
        exchange.close()
    )
    server.start()
    try test(s"http://127.0.0.1:${server.getAddress.getPort}", () => got.get, status)
    finally server.stop(0)
