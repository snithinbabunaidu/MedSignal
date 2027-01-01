package medsignal.api.home

import java.time.{Clock, Instant, ZoneOffset}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.ConnectionIO
import doobie.implicits.*
import io.circe.parser.decode
import medsignal.api.{ApiSpecBase, Routes}
import medsignal.api.impact.Answer
import medsignal.api.jobs.Jobs
import medsignal.api.purchases.Concern
import medsignal.api.recall.CaseRoutes
import medsignal.api.site.SiteRoutes
import org.http4s.{Method, Request, Status, Uri}

class HomeRoutesSpec extends ApiSpecBase:

  private val clock = Clock.fixed(Instant.parse("2026-12-31T07:00:00Z"), ZoneOffset.UTC)

  private def page(impact: ConnectionIO[List[Concern]] = doobie.FC.pure(Nil)): HomePage =
    val response = HomeRoutes
      .routes(xa, clock, impact)
      .orNotFound
      .run(Request[IO](Method.GET, Uri.unsafeFromString("/api/home")))
      .unsafeRunSync()
    response.status shouldBe Status.Ok
    decode[HomePage](response.as[String].unsafeRunSync()).fold(e => fail(e.toString), identity)

  private val affected =
    doobie.FC.pure(List(Concern(HomeRulesSpec.recall("D-1", "Class I", Answer.Affected), false)))

  behavior of "GET /api/home"

  it should "answer with every section left out when no other part has tables" in {
    sql("DROP TABLE signal")
    sql("DROP TABLE change_event")
    val empty = page(affected)
    (empty.recalls, empty.alerts, empty.pulls, empty.openCases) shouldBe (None, None, None, None)
    (empty.earlyNotices, empty.shortages, empty.signalsPublished) shouldBe (None, None, false)
    empty.setup shouldBe Setup(None, None, None, None, None)
    empty.freshness shouldBe Freshness(None, None, true, false)
    // the questions are still answered: by saying what is not there
    empty.signals.map(s => (s.published, s.count, s.top)) shouldBe Some((false, 0L, Nil))
    empty.changes shouldBe Some(HomeRules.NoChangeRecord)
    (empty.recallNews, empty.newNotices) shouldBe (None, None)
    empty.answers shouldBe Answers(
      "Signals are not published on this installation.",
      "Recalls could not be matched.",
      "Part of this could not be read, so it is not known whether anything changed."
    )
  }

  it should "read the recalls, cases, feed run and formulary when they are there" in {
    publishRecalls()
    CaseRoutes.ensureTables.transact(xa).unsafeRunSync()
    Jobs.ensureTables.transact(xa).unsafeRunSync()
    SiteRoutes.ensureTables.transact(xa).unsafeRunSync()
    sql("""INSERT INTO recall_notice VALUES ('D-1', NULL, 'Class I', 'Ongoing', 'r', 'p', 'c', 'f',
          DATE '2026-12-28', 'u', 0, 0, TRUE, FALSE)""")
    sql("""INSERT INTO job_run (name, ran_at, ok, message) VALUES
          ('recall-feed', TIMESTAMP '2026-12-31 05:00:00', TRUE, 'ok'),
          ('recall-feed', TIMESTAMP '2026-12-31 06:00:00', FALSE, 'down')""")
    sql("""INSERT INTO recall_case_event (recall_number, step, assessment, note, user_name, recorded_at)
          VALUES ('D-9', 'assess', 'affects_us', NULL, 'ab', TIMESTAMP '2026-12-30 10:00:00')""")

    val read = page(affected)
    read.recalls.map(r => (r.affected, r.urgent.map(_.recallNumber))) shouldBe Some((1, List("D-1")))
    read.openCases shouldBe Some(1)
    read.freshness.newestReport.map(_.toString) shouldBe Some("2026-12-28")
    read.freshness.lastFeedSuccess shouldBe Some("2026-12-31T05:00")
    read.freshness.stale shouldBe false
    read.setup.formulary shouldBe Some(false)
  }

  it should "leave out only the recalls when matching them fails" in {
    val broken = page(doobie.FC.raiseError(new RuntimeException("boom")))
    broken.recalls shouldBe None
    broken.openCases shouldBe Some(1)
  }

  it should "count alerts waiting and overdue, and none before the tables exist" in {
    page().alerts shouldBe None
    // from here on the tables are the ones the app itself makes, so a renamed column fails here
    Routes.ensureTables.transact(xa).unsafeRunSync()
    page().alerts shouldBe Some(AlertFigures(0, 0))
    List("late" -> "2026-12-30", "due" -> "2027-01-02", "seen" -> "2026-12-30", "done" -> "2026-12-30")
      .foreach { (id, due) =>
        sql(
          s"""INSERT INTO alert (alert_id, kind, object_key, classification, title, detail, raised_at, due_at)
              VALUES ('$id', 'recall', '$id', 'Class I', 't', 'd', TIMESTAMP '2026-12-29 00:00:00',
              TIMESTAMP '$due 00:00:00')"""
        )
      }
    List("seen" -> "acknowledged", "done" -> "resolved", "late" -> "sent").foreach { (id, step) =>
      sql(s"""INSERT INTO alert_event (alert_id, step, user_name, recorded_at)
            VALUES ('$id', '$step', 'ab', TIMESTAMP '2026-12-29 01:00:00')""")
    }
    page().alerts shouldBe Some(AlertFigures(2, 1))
  }

  it should "count the pulls waiting by the newest request of each unit" in {
    page().pulls shouldBe Some(PullFigures(0, 0, 0))
    List(
      (1, "D-1", "icu", "2026-12-30"),
      (2, "D-1", "icu", "2027-01-02"),
      (3, "D-1", "er", "2026-12-30"),
      (4, "D-2", "er", "2026-12-30")
    ).foreach { (id, recall, unit, due) =>
      sql(s"""INSERT INTO pull_task (task_id, recall_number, unit_id, unit_name, asked_by, asked_at, due_at)
            VALUES ($id, '$recall', '$unit', '$unit', 'ab', TIMESTAMP '2026-12-29 00:00:00',
            TIMESTAMP '$due 00:00:00')""")
    }
    sql("""INSERT INTO pull_event (task_id, step, quantity, user_name, recorded_at)
          VALUES (4, 'confirmed', 0, 'ab', TIMESTAMP '2026-12-29 01:00:00')""")
    page().pulls shouldBe Some(PullFigures(2, 1, 2))
  }

  it should "show the early notices of the last seven days" in {
    sql(
      """INSERT INTO early_notice VALUES
          ('https://a', 'new', 'c', NULL, TIMESTAMP '2026-12-29 00:00:00', NULL, TIMESTAMP '2026-12-29 00:00:00'),
          ('https://b', 'old', 'c', NULL, TIMESTAMP '2026-12-01 00:00:00', NULL, TIMESTAMP '2026-12-29 00:00:00')"""
    )
    page().earlyNotices.map(n => (n.count, n.latest.map(_.title))) shouldBe Some((1, List("new")))
  }

  it should "say which setup steps are done, and count shortages once the list is loaded" in {
    def user(id: String): Unit =
      sql(
        s"""INSERT INTO app_user (user_id, username, name, name_key, role, password_hash, disabled, created_at)
            VALUES ('$id', 'u$id', 'n$id', 'n$id', 'admin', 'h', FALSE, TIMESTAMP '2026-12-01 00:00:00')"""
      )
    user("1")
    val before = page()
    before.setup shouldBe Setup(Some(false), Some(false), Some(false), Some(false), Some(false))
    before.shortages shouldBe None

    user("2")
    sql("INSERT INTO purchase (line_key, upload_id, line_no) VALUES ('k', 'u', 1)")
    sql("""INSERT INTO unit_event (unit_id, name, active, user_name, recorded_at)
          VALUES ('u', 'ICU', TRUE, 'ab', TIMESTAMP '2026-12-01 00:00:00')""")
    sql("""INSERT INTO check_event (checked_at, user_name, answer, recalls)
          VALUES (TIMESTAMP '2026-12-01 00:00:00', 'ab', 'no_match', '')""")
    sql("INSERT INTO site_formulary (line_no, name, ndc, rxcui) VALUES (1, 'cisplatin', NULL, NULL)")
    sql("INSERT INTO shortage_load (loaded_at, records) VALUES (TIMESTAMP '2026-12-31 00:00:00', 2)")
    List("Current", "Resolved").foreach { status =>
      sql(
        s"""INSERT INTO shortage (shortage_id, generic_name, status, first_seen_at, last_seen_at, is_current)
            VALUES ('$status', 'Cisplatin Injection', '$status', TIMESTAMP '2026-12-30 00:00:00',
            TIMESTAMP '2026-12-31 00:00:00', TRUE)"""
      )
    }
    val after = page()
    after.setup shouldBe Setup(Some(true), Some(true), Some(true), Some(true), Some(true))
    after.shortages shouldBe Some(1)
  }
