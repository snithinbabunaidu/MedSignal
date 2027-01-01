package medsignal.api.recall

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.Json
import io.circe.syntax.*
import medsignal.api.ApiSpecBase
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.circe.*

class CaseRoutesSpec extends ApiSpecBase:

  CaseRoutes.ensureTables.transact(xa).unsafeRunSync()

  private def post(
      number: String,
      step: String,
      assessed: Option[String] = None,
      note: Option[String] = None,
      user: String = "zb"
  ): (Status, Json) =
    call(
      Request[IO](Method.POST, Uri.unsafeFromString(s"/api/cases/$number/steps"))
        .withEntity(StepRequest(step, assessed, note, user).asJson)
    )

  behavior of "the recall cases"

  it should "be empty at first, and answer 503 for a recall before recalls are published" in {
    as[List[CaseSummary]](get("/api/cases")._2) shouldBe empty
    get("/api/cases/D-1")._1 shouldBe Status.ServiceUnavailable
  }

  it should "record assess, pull, notify and close with name and time" in {
    sql("""CREATE TABLE recall_notice (recall_number VARCHAR PRIMARY KEY, rxcui VARCHAR, classification VARCHAR,
          status VARCHAR, reason VARCHAR, product_text VARCHAR, code_text VARCHAR, firm VARCHAR, report_date DATE,
          source_url VARCHAR, ndcs INT, lots INT, all_lots BOOLEAN, lot_range BOOLEAN)""")
    sql("""CREATE TABLE recall_code (recall_number VARCHAR, kind VARCHAR, code VARCHAR, product VARCHAR,
          field VARCHAR, found VARCHAR, found_at INT)""")
    sql("""INSERT INTO recall_notice VALUES ('D-1', NULL, 'Class I', 'Ongoing', 'r', 'p', 'Lot A1', 'f',
          DATE '2026-01-01', 'u', 0, 1, FALSE, FALSE)""")
    sql("INSERT INTO recall_code VALUES ('D-1', 'lot', 'A1', NULL, 'code_info', 'A1', 4)")

    post("D-1", "assess", Some("affects_us"))._1 shouldBe Status.Created
    post("D-1", "pull", note = Some("ward 3"), user = "ab")._1 shouldBe Status.Created
    post("D-1", "notify")._1 shouldBe Status.Created
    post("D-1", "close")._1 shouldBe Status.Created

    val detail = as[CaseDetail](get("/api/cases/D-1")._2)
    detail.events.map(e => (e.step, e.user)) shouldBe
      List(("assess", "zb"), ("pull", "ab"), ("notify", "zb"), ("close", "zb"))
    detail.events.forall(_.at.nonEmpty) shouldBe true
    (detail.closed, detail.allowed, detail.recall.lots) shouldBe (true, List("assess"), List("A1"))
    as[List[CaseSummary]](get("/api/cases")._2).map(c =>
      (c.recallNumber, c.closed, c.classification)
    ) shouldBe
      List(("D-1", true, Some("Class I")))
  }

  it should "refuse a step that does not follow, a blank name and an unknown recall" in {
    post("D-1", "pull")._1 shouldBe Status.Conflict
    post("D-1", "assess", Some("not_us"), user = " ")._1 shouldBe Status.BadRequest
    post("D-9", "assess", Some("not_us"))._1 shouldBe Status.NotFound
    get("/api/cases/D-9")._1 shouldBe Status.NotFound
    as[CaseDetail](get("/api/cases/D-1")._2).events should have size 4
  }
