package medsignal.api

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.Json
import io.circe.syntax.*
import org.http4s.{Method, Request, Status}
import org.http4s.circe.*
import org.http4s.implicits.*

class TriageRoutesSpec extends ApiSpecBase:

  private def post(body: Json): (Status, Json) =
    call(Request[IO](Method.POST, uri"/api/triage").withEntity(body))

  private def rows: Long =
    sql"SELECT COUNT(*) FROM triage_event".query[Long].unique.transact(xa).unsafeRunSync()

  private val valid =
    TriageRequest("1373458", " fournier's gangrene ", "escalate", Some("check labels"), "zb")

  behavior of "POST /api/triage"

  it should "insert one row and answer 201 with the stored decision" in {
    val (status, json) = post(valid.asJson)
    status shouldBe Status.Created
    val stored = as[TriageDecision](json)
    stored.term shouldBe "FOURNIER'S GANGRENE"
    stored.decision shouldBe "escalate"
    stored.eventId should not be empty
    rows shouldBe 1L
  }

  it should "answer 400 to an unknown decision" in {
    post(valid.copy(decision = "ignore").asJson)._1 shouldBe Status.BadRequest
  }

  it should "answer 400 to a blank user" in {
    post(valid.copy(user = " ").asJson)._1 shouldBe Status.BadRequest
  }

  it should "answer 400 to a body that is not a triage request" in {
    post(Json.obj("rxcui" -> "1".asJson))._1 shouldBe Status.BadRequest
  }

  it should "answer 404 to an unknown signal" in {
    post(valid.copy(term = "HEADACHE").asJson)._1 shouldBe Status.NotFound
  }

  it should "leave two rows after two posts" in {
    val before = rows
    post(valid.asJson)._1 shouldBe Status.Created
    post(valid.copy(decision = "dismiss").asJson)._1 shouldBe Status.Created
    rows shouldBe before + 2
  }
