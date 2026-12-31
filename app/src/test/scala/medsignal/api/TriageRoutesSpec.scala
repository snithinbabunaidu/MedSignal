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
    post(valid.copy(decision = "dismiss", reason = Some("known_effect")).asJson)._1 shouldBe Status.Created
    rows shouldBe before + 2
  }

  private def status(rxcui: String, term: String): String =
    as[List[SignalRow]](get("/api/signals?category=all&clusters=all")._2)
      .find(r => r.signal.rxcui == rxcui && r.signal.term == term)
      .map(_.signal.triageStatus)
      .get

  it should "refuse to dismiss without a listed reason, and 'other' without a note" in {
    val dismiss = valid.copy(decision = "dismiss", note = None)
    post(dismiss.asJson)._1 shouldBe Status.BadRequest
    post(dismiss.copy(reason = Some("because")).asJson)._1 shouldBe Status.BadRequest
    post(dismiss.copy(reason = Some("other")).asJson)._1 shouldBe Status.BadRequest
  }

  it should "reopen a dismissed signal only when its cases grow materially" in {
    val term = "FOURNIER'S GANGRENE"
    val (code, json) = post(valid.copy(decision = "dismiss", reason = Some("known_effect")).asJson)
    code shouldBe Status.Created
    val before = as[TriageDecision](json).cases.get
    status("1373458", term) shouldBe "dismiss"
    def cases(n: Long): Unit =
      sql(s"UPDATE signal SET a = $n WHERE rxcui = '1373458' AND term = 'FOURNIER''S GANGRENE'")
    val enough = math.max(before + 5, (before * 3 + 1) / 2)
    cases(enough - 1)
    status("1373458", term) shouldBe "dismiss"
    cases(enough)
    status("1373458", term) shouldBe "reopened"
    as[List[SignalRow]](get("/api/signals?status=open&category=all&clusters=all")._2)
      .map(_.signal.term) should contain(term)
    cases(before)
  }

  it should "give the history of a signal, newest first" in {
    val (code, json) = get("/api/triage?rxcui=1373458&term=fournier's%20gangrene")
    code shouldBe Status.Ok
    val history = as[List[TriageDecision]](json)
    history.length shouldBe rows.toInt
    history.head.reason shouldBe Some("known_effect")
    history.map(_.decidedAt) shouldBe history.map(_.decidedAt).sorted.reverse
  }
