package medsignal.api.site

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.syntax.*
import medsignal.api.ApiSpecBase
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.circe.*

class WatchRoutesSpec extends ApiSpecBase:

  SiteRoutes.ensureTables.transact(xa).unsafeRunSync()

  behavior of "GET /api/watched"

  it should "answer 503 before the recall texts are published" in {
    get("/api/watched")._1 shouldBe Status.ServiceUnavailable
  }

  it should "list the open recalls of the uploaded formulary" in {
    sql("""CREATE TABLE recall_notice (recall_number VARCHAR PRIMARY KEY, rxcui VARCHAR, classification VARCHAR,
          status VARCHAR, reason VARCHAR, product_text VARCHAR, code_text VARCHAR, firm VARCHAR, report_date DATE,
          source_url VARCHAR, ndcs INT, lots INT, all_lots BOOLEAN, lot_range BOOLEAN)""")
    sql("""CREATE TABLE recall_code (recall_number VARCHAR, kind VARCHAR, code VARCHAR, product VARCHAR,
          field VARCHAR, found VARCHAR, found_at INT)""")
    sql(
      """INSERT INTO recall_notice VALUES ('D-1', NULL, 'Class I', 'Ongoing', 'r', 'NDC 0591-2170-19', 'Lot A1',
          'f', DATE '2026-01-01', 'u', 1, 1, FALSE, FALSE)"""
    )
    sql(
      """INSERT INTO recall_notice VALUES ('D-2', NULL, 'Class II', 'Terminated', 'r', 'NDC 0591-2170-19', 'Lot A2',
          'f', DATE '2026-01-01', 'u', 1, 1, FALSE, FALSE)"""
    )
    sql("""INSERT INTO recall_code VALUES ('D-1', 'ndc11', '00591217019', '005912170', 'product_description',
          '0591-2170-19', 4)""")
    val upload = UploadRequest("zb", "f.csv", "ndc\n0591-2170-05\n")
    call(
      Request[IO](Method.POST, Uri.unsafeFromString("/api/site/formulary")).withEntity(upload.asJson)
    )._1 shouldBe
      Status.Created
    val (status, json) = get("/api/watched")
    status shouldBe Status.Ok
    val answer = as[Watched](json)
    (answer.formularyLines, answer.ndcOnlyLines, answer.openRecalls) shouldBe (1, 1, 1)
    answer.recalls.map(_.recallNumber) shouldBe List("D-1")
  }
