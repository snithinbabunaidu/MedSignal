package medsignal.api.alerts

import java.net.InetAddress

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*
import medsignal.api.impact.Answer
import org.http4s.circe.*
import org.http4s.{Method, Request, Status, Uri}

class DeliverySpec extends AlertSpecBase:

  private def resolves(ip: String): String => List[InetAddress] = _ => List(InetAddress.getByName(ip))

  behavior of "webhook delivery"

  it should "refuse plain http, credentials and every local or private address" in {
    Ssrf.check("http://example.com/x", resolves("93.184.216.34")).isLeft shouldBe true
    Ssrf.check("https://u:p@example.com/x", resolves("93.184.216.34")).isLeft shouldBe true
    Ssrf.check("ftp://example.com", resolves("93.184.216.34")).isLeft shouldBe true
    Ssrf.check("not a url").isLeft shouldBe true
    val refused = List(
      "127.0.0.1",
      "0.0.0.0",
      "10.1.2.3",
      "172.16.0.1",
      "172.31.255.255",
      "192.168.1.1",
      "169.254.169.254",
      "100.64.0.1",
      "224.0.0.1",
      "255.255.255.255",
      "::1",
      "::",
      "fe80::1",
      "fc00::1",
      "fd00:ec2::254",
      "::ffff:127.0.0.1",
      "64:ff9b::a9fe:a9fe",
      "2002:7f00:1::"
    )
    refused.filter(ip => Ssrf.check("https://example.com/x", resolves(ip)).isRight) shouldBe empty
    List("93.184.216.34", "2606:4700::1111").foreach(ip =>
      Ssrf.check("https://example.com/x", resolves(ip)).isRight shouldBe true
    )
    Ssrf.check("https://localhost/x").isLeft shouldBe true
    Ssrf.check("https://[::1]/x").isLeft shouldBe true
  }

  it should "refuse a name when any of its addresses is private, and say nothing of the address" in {
    val both = (_: String) => List("93.184.216.34", "10.0.0.1").map(InetAddress.getByName)
    val refused = Ssrf.check("https://example.com/SECRET", both)
    refused.isLeft shouldBe true
    refused.left.getOrElse("") should not include "SECRET"
  }

  it should "refuse a private address when settings are saved" in {
    val body = SettingsRequest(
      Some("https://127.0.0.1/SECRET"),
      "generic",
      None,
      4,
      24,
      72,
      "Class III",
      Some("a")
    ).asJson
    val request = Request[IO](Method.POST, Uri.unsafeFromString("/api/alert-settings")).withEntity(body)
    val routes = AlertRoutes.routes(xa, clockAt(0), new Sender(), None)
    val response = routes.orNotFound.run(request).unsafeRunSync()
    response.status shouldBe Status.BadRequest
    response.as[String].unsafeRunSync() should not include "SECRET"
  }

  it should "shape the body for each kind of webhook" in {
    val line = Line(
      "Class I",
      "Drug <!channel> [x](y)",
      Some("D-1"),
      Some("affected"),
      "2027-01-01T12:00",
      Some("https://m/case.html?recall=D-1")
    )
    val teams = Payloads.body("teams", "Head", escalation = false, List(line))
    teams.hcursor.downField("attachments").downArray.downField("content").get[String]("type") shouldBe
      Right("AdaptiveCard")
    val slack = Payloads.body("slack", "Head", escalation = false, List(line))
    val text = slack.hcursor.get[String]("text").getOrElse("")
    text should include("Class I · Drug")
    text should include("D-1 · affected · acknowledge by 2027-01-01 12:00 UTC")
    text should not include "<!channel>"
    val generic = Payloads.body("generic", "Head", escalation = true, List(line))
    generic.hcursor.get[Boolean]("escalation") shouldBe Right(true)
    generic.hcursor.downField("alerts").downArray.get[String]("recallNumber") shouldBe Right("D-1")
  }

  it should "send a new alert once, and again to the escalation address when late" in withServer {
    (url, got, _) =>
      reset()
      settings(Some(s"$url/main"), escalation = Some(s"$url/boss"))._1 shouldBe Status.Ok
      val recalls = List(recall("A", answer = Answer.Affected))
      run(recalls)
      run(recalls, 1)
      got().map(_._1) shouldBe List("/main")
      got().head._2.noSpaces should include("https://med.example.org/case.html?recall=A")
      run(recalls, 4)
      run(recalls, 5)
      got().map(_._1) shouldBe List("/main", "/boss")
      list("all", 5).head.events.map(_.step) shouldBe List("sent", "escalated", "sent")
  }

  it should "not send what was raised before a webhook was set, or below the minimum class" in withServer {
    (url, got, _) =>
      reset()
      run(List(recall("BEFORE")))
      settings(Some(url), minimum = "Class I", hours = 0.5)
      run(List(recall("BEFORE"), recall("TWO", "Class II")), 1)
      got() shouldBe empty
  }

  it should "send many as one summary" in withServer { (url, got, _) =>
    reset()
    settings(Some(url))
    run((1 to 30).toList.map(i => recall(s"R-$i")))
    got() should have size 1
    got().head._2.hcursor.get[String]("text").getOrElse("") should include("30 new recall alerts")
  }

  it should "record a failure, wait longer each time and stop" in withServer { (url, got, status) =>
    reset()
    status.set(500)
    settings(Some(s"$url/SECRET"))
    val recalls = List(recall("A", "Class III"))
    run(recalls)
    run(recalls, 0.05)
    got() should have size 1
    (1 to 40).foreach(i => run(recalls, i * 0.25))
    got() should have size AlertRules.MaxAttempts
    val events = list("all", 11).head.events
    events.count(_.step == "send_failed") shouldBe AlertRules.MaxAttempts
    events.last.note.getOrElse("") should include("the server answered 500")
    events.flatMap(_.note).mkString should not include "SECRET"
  }

  it should "send a test only when asked and not follow a redirect" in withServer { (url, got, status) =>
    reset()
    settings(Some(s"$url/t"))
    got() shouldBe empty
    val ask = Json.obj("target" -> "webhook".asJson)
    send(Method.POST, "/api/alert-settings/test", ask)._2.hcursor.get[Boolean]("ok") shouldBe Right(true)
    got() should have size 1
    status.set(302)
    val failed = send(Method.POST, "/api/alert-settings/test", ask)._2
    failed.hcursor.get[String]("message") shouldBe Right("Not sent: the server answered 302.")
  }
