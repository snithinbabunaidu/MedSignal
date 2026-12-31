package medsignal.api.recall

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import medsignal.api.ApiSpecBase
import medsignal.api.site.Csv
import org.http4s.{Method, Request, Status, Uri}

class RecallExportRoutesSpec extends ApiSpecBase:

  behavior of "GET /api/export/recalls"

  it should "answer 503 before the recalls are published, and 400 to an unknown format" in {
    get("/api/export/recalls")._1 shouldBe Status.ServiceUnavailable
    get("/api/export/recalls?format=xml")._1 shouldBe Status.BadRequest
    get("/api/export/recalls?status=shut")._1 shouldBe Status.BadRequest
  }

  it should "give the open recalls with their codes, and list one with none" in {
    sql("""CREATE TABLE recall_notice (recall_number VARCHAR PRIMARY KEY, rxcui VARCHAR, classification VARCHAR,
          status VARCHAR, reason VARCHAR, product_text VARCHAR, code_text VARCHAR, firm VARCHAR, report_date DATE,
          source_url VARCHAR, ndcs INT, lots INT, all_lots BOOLEAN, lot_range BOOLEAN)""")
    sql("""CREATE TABLE recall_code (recall_number VARCHAR, kind VARCHAR, code VARCHAR, product VARCHAR,
          field VARCHAR, found VARCHAR, found_at INT)""")
    sql(
      """INSERT INTO recall_notice VALUES ('D-1', NULL, 'Class I', 'Ongoing', 'glass, "particles"', 'p', 'Lot A1, B2',
          'f', DATE '2026-02-01', 'u', 1, 2, FALSE, FALSE)"""
    )
    sql("""INSERT INTO recall_notice VALUES ('D-2', NULL, 'Class II', 'Ongoing', 'r', 'soap', '', 'f',
          DATE '2026-01-01', 'u', 0, 0, FALSE, FALSE)""")
    sql("""INSERT INTO recall_notice VALUES ('D-3', NULL, 'Class II', 'Terminated', 'r', 'x', 'All', 'f',
          DATE '2025-01-01', 'u', 0, 0, TRUE, FALSE)""")
    sql("""INSERT INTO recall_code VALUES
          ('D-1', 'lot', 'B2', NULL, 'code_info', 'B2', 8), ('D-1', 'lot', 'A1', NULL, 'code_info', 'A1', 4),
          ('D-1', 'ndc11', '00591217019', '005912170', 'product_description', '0591-2170-19', 0)""")

    val (status, json) = get("/api/export/recalls")
    status shouldBe Status.Ok
    val answer = as[RecallExport](json)
    answer.latestReportDate.map(_.toString) shouldBe Some("2026-02-01")
    answer.recalls.map(r => (r.recallNumber, r.lots, r.ndcs.map(_.code))) shouldBe
      List(("D-1", List("A1", "B2"), List("00591217019")), ("D-2", Nil, Nil))
    as[RecallExport](get("/api/export/recalls?status=all")._2).recalls should have size 3
  }

  it should "give the same as CSV, with quoted text and dashed NDCs" in {
    val request = Request[IO](Method.GET, Uri.unsafeFromString("/api/export/recalls?format=csv"))
    val body = app.run(request).flatMap(_.as[String]).unsafeRunSync()
    val rows = Csv.parse(body).map(_.map(_.cells))
    rows.map(_.size) shouldBe Right(3)
    val row = rows.toOption.get.head.zip(rows.toOption.get(1)).toMap
    row("reason") shouldBe "glass, \"particles\""
    row("ndc11") shouldBe "00591-2170-19"
    row("lots") shouldBe "A1;B2"
  }
