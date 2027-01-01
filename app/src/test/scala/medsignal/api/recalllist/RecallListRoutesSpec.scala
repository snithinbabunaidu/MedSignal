package medsignal.api.recalllist

import java.time.LocalDate

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.ConnectionIO
import doobie.implicits.*
import io.circe.parser.decode
import medsignal.api.{ApiSpecBase, Routes}
import medsignal.api.impact.Answer
import medsignal.api.purchases.SiteRecall
import org.http4s.{Method, Request, Status, Uri}

class RecallListRoutesSpec extends ApiSpecBase:

  Routes.ensureTables.transact(xa).unsafeRunSync()

  private def recall(number: String, cls: String, status: String, date: String, product: String): Unit =
    sql(
      s"""INSERT INTO recall_notice (recall_number, classification, status, reason, product_text, firm,
          report_date, ndcs, lots, all_lots, lot_range)
          VALUES ('$number', '$cls', '$status', 'glass', '$product', 'Acme', DATE '$date', 0, 0, FALSE, FALSE)"""
    )

  recall("D-1", "Class II", "Ongoing", "2026-12-01", "cisplatin 100% solution")
  recall("D-2", "Class I", "Ongoing", "2026-11-01", "heparin")
  recall("D-3", "Class III", "Ongoing", "2026-12-20", "saline")
  recall("D-4", "Class I", "Terminated", "2026-12-30", "old heparin")
  sql("""INSERT INTO recall_code (recall_number, kind, code, product, field, found, found_at) VALUES
        ('D-3', 'ndc11', '00591217019', '005912170', 'product_description', '0591-2170-19', 0),
        ('D-2', 'lot', 'AB12', NULL, 'code_info', 'AB12', 0)""")
  sql("""INSERT INTO recall_case_event (recall_number, step, assessment, user_name, recorded_at) VALUES
        ('D-2', 'assess', 'affects_us', 'ab', TIMESTAMP '2026-12-02 00:00:00'),
        ('D-3', 'assess', 'not_us', 'ab', TIMESTAMP '2026-12-02 00:00:00'),
        ('D-3', 'close', NULL, 'ab', TIMESTAMP '2026-12-02 01:00:00')""")

  private def mine(number: String, answer: Answer) =
    SiteRecall(
      number,
      "Class I",
      "Ongoing",
      None,
      None,
      None,
      LocalDate.of(2026, 12, 1),
      None,
      answer,
      s"why $number",
      None,
      Nil
    )

  private val impact: ConnectionIO[List[SiteRecall]] =
    doobie.FC.pure(List(mine("D-2", Answer.Affected), mine("D-3", Answer.CannotTell)))

  private def ask(query: String): (Status, String) =
    val response = RecallListRoutes
      .routes(xa, impact)
      .orNotFound
      .run(Request[IO](Method.GET, Uri.unsafeFromString(s"/api/recall-list$query")))
      .unsafeRunSync()
    (response.status, response.as[String].unsafeRunSync())

  private def page(query: String): RecallPage =
    val (status, body) = ask(query)
    status shouldBe Status.Ok
    decode[RecallPage](body).fold(e => fail(s"$e: $body"), identity)

  private def numbers(query: String) = page(query).items.map(_.recallNumber)

  behavior of "GET /api/recall-list"

  it should "list open recalls newest first, with the site's answers and the case states" in {
    val read = page("?view=all")
    read.items.map(i => (i.recallNumber, i.answer, i.caseState)) shouldBe List(
      ("D-3", Some(Answer.CannotTell), "closed"),
      ("D-1", None, "none"),
      ("D-2", Some(Answer.Affected), "open")
    )
    (read.total, read.counts) shouldBe (3, RecallCounts(1, 1, 3))
    read.items.map(_.why) shouldBe List("why D-3", "", "why D-2")
  }

  it should "page in the database, and say that closed recalls are not compared" in {
    val first = page("?status=all&size=2")
    (first.total, first.items.map(_.recallNumber)) shouldBe (4, List("D-4", "D-3"))
    (first.items.head.answer, first.items.head.why) shouldBe (None, RecallListRoutes.ClosedNotCompared)
    numbers("?status=all&size=2&page=2") shouldBe List("D-1", "D-2")
    numbers("?status=all&page=9") shouldBe Nil
  }

  it should "search number, product, firm, reason, NDC and lot, and filter by class" in {
    numbers("?q=d-1") shouldBe List("D-1")
    numbers("?q=HEPARIN") shouldBe List("D-2")
    numbers("?q=acme") should have size 3
    numbers("?q=glass&class=Class%20I") shouldBe List("D-2")
    numbers("?q=0591-2170-19") shouldBe List("D-3")
    numbers("?q=00591-2170") shouldBe List("D-3")
    numbers("?q=ab12") shouldBe List("D-2")
    page("?q=ab12").counts shouldBe RecallCounts(1, 0, 1)
  }

  it should "take wildcards and quotes as plain text, and refuse a bad parameter" in {
    numbers("?q=100%25") shouldBe List("D-1")
    numbers("?q=%25%25") shouldBe Nil
    numbers("?q=_") shouldBe Nil
    numbers("?q=%27%20OR%201%3D1%20--") shouldBe Nil
    ask("?view=ours")._1 shouldBe Status.BadRequest
  }
