package medsignal.api.reports

import java.time.{Clock, Instant, LocalDate, ZoneId, ZoneOffset}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.Json
import io.circe.parser.parse
import medsignal.api.{ApiSpecBase, Routes}
import medsignal.api.impact.Answer
import medsignal.api.purchases.{SiteItem, SiteRecall}
import medsignal.api.recall.CaseRoutes
import medsignal.api.site.SiteRoutes
import org.http4s.{Method, Request, Response, Status, Uri}

/** The report routes against the tables of the other parts, made here from the contract. */
class ReportRoutesSpec extends ApiSpecBase:

  (CaseRoutes.ensureTables, SiteRoutes.ensureTables) match
    case (cases, site) => cases.transact(xa).unsafeRunSync(); site.transact(xa).unsafeRunSync()

  private val clock = Clock.fixed(Instant.parse("2027-01-05T12:00:00Z"), ZoneOffset.UTC)
  private val settings = ReportSettings("St. Mary", ZoneId.of("America/Chicago"))

  private val siteRecall = SiteRecall(
    "D-1-2026",
    "Class I",
    "Ongoing",
    Some("Acme"),
    Some("particles"),
    Some("heparin"),
    LocalDate.parse("2026-11-30"),
    None,
    Answer.Affected,
    "why",
    None,
    List(
      SiteItem(
        "purchase",
        "Heparin 5,000",
        Some("00409123401"),
        Some("A1"),
        None,
        None,
        Answer.Affected,
        "lot"
      )
    )
  )

  private def send(path: String): (Response[IO], String) =
    val routes = ReportRoutes.routes(xa, clock, settings, doobie.FC.pure(List(siteRecall))).orNotFound
    val response = routes.run(Request[IO](Method.GET, Uri.unsafeFromString(path))).unsafeRunSync()
    (response, response.as[String].unsafeRunSync())

  private def json(path: String): (Status, Json) =
    val (response, body) = send(path)
    (response.status, parse(body).fold(e => fail(s"$body $e"), identity))

  behavior of "the reports before anything is recorded"

  it should "give an empty month without the tables of other parts" in {
    val (status, body) = json("/api/reports/packet?month=2026-11")
    status shouldBe Status.Ok
    val packet = as[Packet](body)
    packet.recalls shouldBe empty
    packet.summary should include("no recall activity")
    packet.shortages.note should startWith("Not available")
    packet.stamp.siteName shouldBe "St. Mary"
  }

  it should "refuse a bad or future month and bad dates, and answer 503 before recalls are published" in {
    json("/api/reports/packet?month=2026-13")._1 shouldBe Status.BadRequest
    json("/api/reports/packet?month=2027-02")._1 shouldBe Status.BadRequest
    json("/api/reports/activity?from=2026-12-02&to=2026-12-01")._1 shouldBe Status.BadRequest
    json("/api/reports/activity?from=x&to=2026-12-01")._1 shouldBe Status.BadRequest
    json("/api/reports/recall/D-1-2026")._1 shouldBe Status.ServiceUnavailable
  }

  behavior of "the reports of recorded work"

  private def setUp(): Unit =
    publishRecalls()
    sql("""INSERT INTO recall_notice VALUES ('D-1-2026', NULL, 'Class I', 'Ongoing', 'particles',
          'Heparin 5,000', 'Lot A1', 'Acme', DATE '2026-11-30', 'https://fda.example', 1, 1, FALSE, FALSE)""")
    sql("INSERT INTO recall_code VALUES ('D-1-2026', 'lot', 'A1', NULL, 'code_info', 'A1', 4)")
    // the tables are the ones the app itself makes, so a renamed column fails here
    Routes.ensureTables.transact(xa).unsafeRunSync()
    sql("""INSERT INTO alert (alert_id, kind, object_key, classification, title, detail, raised_at, due_at,
          recall_number, answer) VALUES ('1', 'recall', 'D-1-2026|Ongoing', 'Class I', 'Class I recall', '',
          TIMESTAMP '2026-12-01 14:00:00', TIMESTAMP '2026-12-01 18:00:00', 'D-1-2026', 'affected')""")
    sql("""INSERT INTO alert (alert_id, kind, object_key, classification, title, detail, raised_at, due_at,
          recall_number, answer) VALUES ('2', 'early_notice', 'https://fda.example/n', 'Not Yet Classified',
          'Early', '', TIMESTAMP '2026-12-02 14:00:00', TIMESTAMP '2026-12-03 14:00:00', NULL, NULL)""")
    sql("""INSERT INTO alert (alert_id, kind, object_key, classification, title, detail, raised_at, due_at,
          recall_number, answer) VALUES ('3', 'backlog', 'backlog:x', 'Class II', 'Older open recalls', '',
          TIMESTAMP '2026-11-01 14:00:00', TIMESTAMP '2026-11-02 14:00:00', NULL, NULL)""")
    sql("INSERT INTO alert_recall VALUES ('1', 'D-1-2026', 1, TRUE)")
    sql("INSERT INTO alert_recall VALUES ('3', 'D-7-2026', 2, FALSE)")
    sql("INSERT INTO alert_recall VALUES ('3', 'D-8-2026', 2, FALSE)")
    sql(
      """INSERT INTO alert_event (event_no, alert_id, step, user_name, note, recorded_at) VALUES (1, '1', 'acknowledged', 'Dana', NULL,
          TIMESTAMP '2026-12-01 16:00:00')"""
    )
    sql("""INSERT INTO recall_case_event (recall_number, step, assessment, note, user_name, recorded_at)
          VALUES ('D-1-2026', 'assess', 'affects_us', '=cmd()', 'Dana', TIMESTAMP '2026-12-01 17:00:00')""")
    sql("""INSERT INTO pull_task (task_id, recall_number, unit_id, unit_name, asked_by, asked_at, due_at)
          VALUES (1, 'D-1-2026', 'icu', 'ICU', 'Dana', TIMESTAMP '2026-12-01 17:00:00',
          TIMESTAMP '2026-12-01 20:00:00')""")
    sql(
      """INSERT INTO pull_event (event_no, task_id, step, quantity, note, user_name, recorded_at)
          VALUES (1, 1, 'confirmed', 3, NULL, 'Lee', TIMESTAMP '2026-12-01 19:00:00')"""
    )
    // New Year's Eve in Chicago, already January in UTC
    sql(
      """INSERT INTO check_event (check_no, checked_at, user_name, code, ndc, lot, name, answer,
          recalls) VALUES (1, TIMESTAMP '2027-01-01 03:00:00', 'Lee', NULL, '00409123401', 'A1',
          NULL, 'affected', 'D-1-2026,D-5-2026')"""
    )
    sql("INSERT INTO site_formulary VALUES (1, 'heparin', NULL, NULL)")
    sql("""INSERT INTO shortage (shortage_id, generic_name, ndc, ndc9, status, update_date, first_seen_at,
          last_seen_at, is_current) VALUES ('1', 'Heparin Sodium', '0409-1234-01', '004091234', 'Current',
          DATE '2026-12-20', TIMESTAMP '2026-12-20 00:00:00', TIMESTAMP '2026-12-31 00:00:00', TRUE)""")
    sql("""INSERT INTO shortage (shortage_id, generic_name, status, update_date, first_seen_at, last_seen_at,
          is_current) VALUES ('2', 'Heparin Gone', 'Current', DATE '2026-12-20',
          TIMESTAMP '2026-12-20 00:00:00', TIMESTAMP '2026-12-21 00:00:00', FALSE)""")

  it should "give the record of a recall with every step, in the site's zone" in {
    setUp()
    val (status, body) = json("/api/reports/recall/D-1-2026")
    status shouldBe Status.Ok
    val r = as[RecallRecord](body)
    r.recall.lots shouldBe List("A1")
    r.milestones.map(_.value) shouldBe List(
      Some("2026-12-01 08:00"),
      Some("Dana, 2026-12-01 10:00"),
      Some("Affects us"),
      Some("1 of 1"),
      None,
      None
    )
    r.units.map(u => (u.unit, u.quantity, u.by)) shouldBe List(("ICU", Some(3), Some("Lee")))
    r.purchases.map(_.label) shouldBe List("Heparin 5,000")
    r.checks.map(c => (c.at, c.what, c.answer)) shouldBe
      List(("2026-12-31 21:00", Some("00409123401, lot A1"), Some("Affected")))
    r.checksNote shouldBe None
  }

  it should "say not found for a recall that does not exist" in {
    json("/api/reports/recall/D-9-2026")._1 shouldBe Status.NotFound
  }

  it should "export the record's timeline as CSV, missing steps included and formulas disarmed" in {
    val (response, body) = send("/api/reports/recall/D-1-2026?format=csv")
    response.status shouldBe Status.Ok
    response.contentType.map(_.mediaType.subType) shouldBe Some("csv")
    body should include("\"'=cmd()\"")
    body should include("\"Case closed\",\"\",\"\",\"\",\"Not recorded\"")
    body should include("\"2026-12-01 14:00\",\"2026-12-01 08:00\"")
  }

  it should "export a date range by the site's days" in {
    val (_, dec) = send("/api/reports/activity?from=2026-12-31&to=2026-12-31&format=csv")
    dec.linesIterator.toList should have size 3 // the header, and the check once for each of its recalls
    dec should include("Package checked: Affected")
    val (_, jan) = send("/api/reports/activity?from=2027-01-01&to=2027-01-05&format=csv")
    jan.linesIterator.toList should have size 1
  }

  it should "give the month's packet with shortages, label changes and signals" in {
    val packet = as[Packet](json("/api/reports/packet?month=2026-12")._2)
    packet.partial shouldBe false
    packet.recalls.map(r => (r.recallNumber, r.isNew, r.open, r.acknowledgedAfter)) shouldBe
      List(("D-1-2026", true, true, Some("2 h 0 min")))
    // the backlog alert is one line, and its recalls are neither rows, overdue nor open
    packet.grouped shouldBe List(
      "One alert groups 2 older recalls that could not be told from your records: not reviewed."
    )
    packet.overdue shouldBe empty
    packet.figures.find(_.label == "Still open").map(_.value) shouldBe Some("1")
    packet.gap shouldBe empty // assessed
    packet.shortages.items.map(_.name) shouldBe List("Heparin Sodium")
    packet.labels.map(_.items.map(l => (l.drug, l.to))) shouldBe Some(
      List((Some("canagliflozin"), Some("7")))
    )
    packet.signals.map(_.items.map(s => (s.drug, s.reaction))) shouldBe
      Some(List(("canagliflozin", "KETOACIDOSIS")))
    packet.signals.map(_.note) shouldBe Some("Reports are not proof of cause.")
  }

  it should "mark the running month as partial" in {
    val packet = as[Packet](json("/api/reports/packet")._2)
    (packet.month, packet.partial) shouldBe (("2027-01", true))
    packet.recalls shouldBe empty // nobody has acted in January
    packet.figures.find(_.label == "Still open").map(_.value) shouldBe Some("1")
  }
