package medsignal.api.alerts

import io.circe.Json
import io.circe.syntax.*
import org.http4s.{Method, Status}

class AlertRoutesSpec extends AlertSpecBase:

  behavior of "the alert routes"

  private def step(
      id: String,
      name: String,
      note: Option[String] = None,
      assignee: Option[String] = None,
      user: String = "zb"
  ) =
    send(Method.POST, s"/api/alerts/$id/steps", AlertStep(name, note, assignee, Some(user)).asJson)

  it should "acknowledge, assign and note, and count for the badge" in {
    reset()
    run(List(recall("A"), recall("B", "Class II")))
    send(Method.GET, "/api/alerts/count", hours = 5)._2 shouldBe
      Json.obj("open" -> 2.asJson, "overdue" -> 1.asJson, "classOne" -> 1.asJson)
    val id = list().head.alertId
    step(id, "assign", Some("call me"), Some("Dana"))._1 shouldBe Status.Created
    step(id, "note", Some("checked the shelf"))._1 shouldBe Status.Created
    val view = as[AlertView](step(id, "acknowledge")._2)
    (view.state, view.acknowledgedBy, view.assignedTo) shouldBe ("acknowledged", Some("zb"), Some("Dana"))
    step(id, "acknowledge")._1 shouldBe Status.Conflict
    send(Method.GET, "/api/alerts/count")._2.hcursor.get[Int]("open") shouldBe Right(1)
  }

  it should "refuse a blank name, an unknown alert, an empty note and an unknown step" in {
    val id = list().head.alertId
    step(id, "note", Some("x"), user = " ")._1 shouldBe Status.BadRequest
    step("nope", "note", Some("x"))._1 shouldBe Status.NotFound
    step(id, "note")._1 shouldBe Status.BadRequest
    step(id, "dance")._1 shouldBe Status.BadRequest
    step(id, "assign")._1 shouldBe Status.BadRequest
  }

  it should "acknowledge many at once with one note" in {
    reset()
    run((1 to 20).toList.map(i => recall(s"R-$i", "Class II")))
    val ids = list().map(_.alertId)
    val request = BulkRequest(ids :+ "nope", Some("reviewed together"), Some("zb")).asJson
    val (status, body) = send(Method.POST, "/api/alerts/acknowledge", request)
    (status, as[BulkResult](body)) shouldBe (Status.Ok, BulkResult(20, 1))
    list().map(a => (a.state, a.events.last.note)).distinct shouldBe
      List(("acknowledged", Some("reviewed together")))
  }

  it should "never give a webhook address back in full" in {
    reset()
    val secret = "https://hooks.example.com/services/T00/SECRETSECRET1234"
    val (status, saved) = settings(Some(secret), "slack", Some(secret.replace("1234", "9876")))
    status shouldBe Status.Ok
    val read = send(Method.GET, "/api/alert-settings")._2
    List(saved, read).foreach(j => j.noSpaces should not include "SECRET")
    as[SettingsView](read).webhook shouldBe Some(MaskedUrl("hooks.example.com", "1234"))
    // left out keeps the address, empty removes it
    as[SettingsView](settings(None, "slack")._2).webhook.map(_.last4) shouldBe Some("1234")
    as[SettingsView](settings(Some(""), "slack")._2).webhook shouldBe None
  }

  it should "refuse bad settings" in {
    settings(None, "email")._1 shouldBe Status.BadRequest
    settings(None, minimum = "Class IV")._1 shouldBe Status.BadRequest
  }
