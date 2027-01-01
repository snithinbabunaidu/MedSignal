package medsignal.api.home

import java.nio.charset.StandardCharsets.UTF_8
import java.sql.Timestamp
import java.time.{Clock, Instant, ZoneOffset}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.ConnectionIO
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.parser.decode
import medsignal.api.{Routes, SignalRow}
import medsignal.api.ai.{AiStore, AiTables}
import medsignal.api.auth.SignInSpecBase
import medsignal.api.impact.Answer
import medsignal.api.purchases.Concern
import org.http4s.{Method, Request, Status, Uri}
import org.scalatest.OneInstancePerTest

/** The three questions of `GET /api/home`. Each test has its own database. */
class HomeQuestionsSpec extends SignInSpecBase with OneInstancePerTest:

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

  private def defaultList: List[SignalRow] =
    as[List[SignalRow]](get("/api/signals?labeled=unlabeled")._2)

  private def unlabeled(drug: String, term: String, score: Double): Unit =
    sql(s"""INSERT INTO signal VALUES ('$drug', '$term', 20, 480, 300, 99200, 5.0, 40.0, 5.0, 3.0, 8.0,
          0.75, 0.1, $score, '2018Q1', FALSE, FALSE, 'unlabeled', 'set', 1, NULL, '34084-4', 'open')""")

  behavior of "the signals of the home page"

  it should "show the count and the top of the default signal list, with what each row needs" in {
    val figures = page().signals.getOrElse(fail("no signals"))
    (figures.published, figures.compared, figures.count, figures.drugsWithoutLabel) shouldBe
      (true, true, 3L, 0)
    figures.top.map(s => (s.rxcui, s.term)) shouldBe
      defaultList.map(r => (r.signal.rxcui, r.signal.term))
    figures.top.head shouldBe SignalHead(
      "1373458",
      "canagliflozin",
      "FOURNIER'S GANGRENE",
      "Fournier's gangrene",
      30,
      Some(30),
      None,
      None,
      "open"
    )
    page().signalsPublished shouldBe true
    page().answers.signals shouldBe "3 reactions in the review queue were not found on the drug's label."
    figures.dataDate shouldBe None
    sql("CREATE TABLE publish_state (table_name VARCHAR, published_at TIMESTAMP)")
    sql("INSERT INTO publish_state VALUES ('signal', TIMESTAMP '2026-12-12 14:17:02')")
    page().signals.flatMap(_.dataDate) shouldBe Some("2026-12-12")
  }

  it should "keep the order and the filters of the signal list's default, and count all of it" in {
    // more than the page shows, ranked in an order that is not the order of the scores
    List("ALPHA", "BRAVO", "CHARLIE", "DELTA", "ECHO", "FOXTROT", "GOLF").zipWithIndex.foreach { (term, i) =>
      unlabeled("6809", term, 1.0 + i / 10.0)
    }
    sql("""INSERT INTO signal_priority VALUES ('6809', 'ALPHA', 1, TRUE), ('6809', 'BRAVO', 2, TRUE),
          ('6809', 'CHARLIE', 2, TRUE), ('6809', 'DELTA', 1, TRUE), ('6809', 'ECHO', 2, TRUE),
          ('6809', 'FOXTROT', 3, FALSE), ('6809', 'GOLF', 1, TRUE),
          ('1373458', 'KETOACIDOSIS', 2, TRUE)""")
    sql("INSERT INTO term_category VALUES ('GOLF', 'efficacy')")
    sql("INSERT INTO pair_flag VALUES ('6809', 'ECHO', 'TEVA', NULL)")

    val list = defaultList
    val figures = page().signals.getOrElse(fail("no signals"))
    figures.count shouldBe list.size.toLong
    figures.top.map(s => (s.rxcui, s.term)) shouldBe list
      .take(HomeRules.Shown)
      .map(r => (r.signal.rxcui, r.signal.term))
    figures.top.map(_.term) shouldBe List("DELTA", "ALPHA", "KETOACIDOSIS", "CHARLIE", "BRAVO")
    figures.top.take(3).map(_.why) shouldBe List(
      Some("Important medical event"),
      Some("Important medical event"),
      Some("Mostly serious, and new or rising")
    )
  }

  it should "name the close reaction the label states without moving the row" in {
    unlabeled("6809", "ANAPHYLACTIC SHOCK", 9.0)
    val before = page().signals.getOrElse(fail("no signals"))
    sql("""INSERT INTO labeled_reaction VALUES ('6809', 'set', 1, 'ANAPHYLACTIC REACTION', 'x1', '43685-7',
          'Anaphylaxis has been reported.', 0, 11, FALSE)""")
    val after = page().signals.getOrElse(fail("no signals"))
    after.top.map(s => s.term -> s.closeOnLabel).head shouldBe
      ("ANAPHYLACTIC SHOCK" -> List("anaphylactic reaction"))
    after.top.map(_.copy(closeOnLabel = Nil)) shouldBe before.top
    after.count shouldBe before.count
  }

  it should "say a decision made on a signal it lists" in {
    sql("""INSERT INTO triage_event (event_id, rxcui, term, decision, user_name, decided_at)
          VALUES ('e', '1373458', 'KETOACIDOSIS', 'review', 'zb', TIMESTAMP '2026-12-30 09:00:00')""")
    page().signals.map(_.top.map(s => s.term -> s.status)).getOrElse(Nil) should contain(
      "KETOACIDOSIS" -> "review"
    )
  }

  it should "say signals are not published when a table of the list is missing" in {
    // what an older publish, without the review queue, looks like
    sql("DROP TABLE signal_priority")
    val read = page()
    read.signals.map(_.published) shouldBe Some(false)
    read.signalsPublished shouldBe false
    read.answers.signals shouldBe "Signals are not published on this installation."
  }

  it should "say the label was never compared instead of saying nothing is missing from it" in {
    sql("UPDATE signal SET labeled_status = 'no_label'")
    val read = page()
    read.signals.map(s => (s.count, s.compared)) shouldBe Some((0L, false))
    read.answers.signals shouldBe "Not known: no signal has been compared with a drug label yet."
  }

  it should "leave out only the signals when reading them fails" in {
    sql("ALTER TABLE signal DROP COLUMN passage")
    val read = page()
    read.signals shouldBe None
    read.answers.signals shouldBe "The signals could not be read."
    read.changes should not be empty
    read.setup.formulary shouldBe None
  }

  it should "keep the figures until a publish or a decision, and read them again after either" in {
    sql("CREATE TABLE publish_state (table_name VARCHAR, published_at TIMESTAMP)")
    sql("INSERT INTO publish_state VALUES ('signal', TIMESTAMP '2026-12-12 14:17:02')")
    val app = HomeRoutes.routes(xa, clock, doobie.FC.pure(Nil)).orNotFound
    def figures: SignalFigures =
      val request = Request[IO](Method.GET, Uri.unsafeFromString("/api/home"))
      val text = app.run(request).flatMap(_.as[String]).unsafeRunSync()
      decode[HomePage](text).toOption.flatMap(_.signals).getOrElse(fail(text))

    figures.count shouldBe 3L
    unlabeled("6809", "ALPHA", 9.0)
    figures.count shouldBe 3L
    sql("""INSERT INTO triage_event (event_id, rxcui, term, decision, user_name, decided_at)
          VALUES ('e', '6809', 'ALPHA', 'review', 'zb', TIMESTAMP '2026-12-30 09:00:00')""")
    (figures.count, figures.top.head.status) shouldBe (4L, "review")
    unlabeled("6809", "BRAVO", 10.0)
    figures.count shouldBe 4L
    sql("UPDATE publish_state SET published_at = TIMESTAMP '2026-12-31 00:00:00'")
    (figures.count, figures.top.head.term) shouldBe (5L, "BRAVO")
  }

  behavior of "the AI reading on the home page"

  private def aiOnly(term: String, negated: Boolean = false): String =
    AiTables.finding("6809", term, "set", 1, "ai_only", Some(s"A sentence about $term."), negated)

  /** Publishes a reading of one label, `sections` of three, with these findings. */
  private def publishAi(sections: Int, findings: String*): Unit =
    AiStore.ensureTables.transact(xa).unsafeRunSync()
    AiTables.run(xa, AiTables.create ++ findings :+ AiTables.read("6809", "set", 1, 3, sections))

  private def decide(term: String, decision: String): Unit =
    AiStore
      .finding("6809", term)
      .flatMap(
        _.traverse_(AiStore.insert(_, decision, None, "priya", Timestamp.valueOf("2026-12-30 09:00:00")))
      )
      .transact(xa)
      .unsafeRunSync()

  /** The figures as one running app answers them, with what it kept from the request before. */
  private def running(): () => SignalFigures =
    val app = HomeRoutes.routes(xa, clock, doobie.FC.pure(Nil)).orNotFound
    () =>
      val request = Request[IO](Method.GET, Uri.unsafeFromString("/api/home"))
      val text = app.run(request).flatMap(_.as[String]).unsafeRunSync()
      decode[HomePage](text).toOption.flatMap(_.signals).getOrElse(fail(text))

  private def marks(figures: SignalFigures): List[(String, Option[String])] =
    figures.top.map(s => s.term -> s.ai)

  it should "mark the listed signals, and count what the AI found of them without moving any" in {
    List("ALPHA", "BRAVO", "CHARLIE", "DELTA", "ECHO").zipWithIndex.foreach { (term, i) =>
      unlabeled("6809", term, 90.0 - i)
    }
    // kept out of the queue by its category, so not one of the reactions the answer counts
    unlabeled("6809", "FOXTROT", 80.0)
    sql("INSERT INTO term_category VALUES ('FOXTROT', 'efficacy')")
    val before = page().signals.getOrElse(fail("no signals"))
    before.ai shouldBe None

    publishAi(
      3,
      aiOnly("ALPHA"),
      aiOnly("BRAVO", negated = true),
      aiOnly("CHARLIE"),
      aiOnly("DELTA"),
      AiTables.finding("6809", "ECHO", "set", 1, "negation_differs", Some("Echo occurred.")),
      aiOnly("FOXTROT"),
      // on a signal the rules found on the label, so not counted either
      AiTables.finding("6809", "LACTIC ACIDOSIS", "set", 1, "rules_only")
    )
    decide("CHARLIE", "confirm")
    decide("DELTA", "reject")

    val after = page().signals.getOrElse(fail("no signals"))
    marks(after) shouldBe List(
      "ALPHA" -> Some("waiting"),
      "BRAVO" -> Some("waiting"),
      "CHARLIE" -> Some("confirm"),
      "DELTA" -> Some("reject"),
      "ECHO" -> Some("waiting")
    )
    // ALPHA and ECHO: a denial is not "on the label", and what a pharmacist answered is checked
    after.ai shouldBe Some(
      AiDoubts(true, 2, "The AI did find 2 of those reactions on the label. Nobody has checked them yet.")
    )
    (after.count, after.top.map(_.copy(ai = None))) shouldBe (before.count, before.top)
    page().answers.signals should startWith(s"${after.count} reactions")
  }

  it should "say nothing about the AI while no reading is published, and no mark where the two agree" in {
    page().signals.map(s => (s.ai, s.top.flatMap(_.ai))) shouldBe Some((None, Nil))
    AiStore.ensureTables.transact(xa).unsafeRunSync()
    AiTables.run(xa, AiTables.create)
    // tables with no label read yet are not a reading
    page().signals.flatMap(_.ai) shouldBe None
    AiTables.run(
      xa,
      List(
        AiTables.finding("1373458", "KETOACIDOSIS", "set", 1, "both", Some("Ketoacidosis has occurred.")),
        AiTables.read("1373458", "set", 1, 3, 2)
      )
    )
    val read = page().signals.getOrElse(fail("no signals"))
    read.top.flatMap(_.ai) shouldBe Nil
    // a label read in part: finding nothing is not agreement
    read.ai.map(_.line) shouldBe Some(
      "No reaction counted here that the AI found on the label is waiting for a check. " +
        "The AI has not read every label in full."
    )
  }

  it should "say the AI reading cannot be read, keep the signals, and try again" in {
    sql("CREATE TABLE publish_state (table_name VARCHAR, published_at TIMESTAMP)")
    unlabeled("6809", "ALPHA", 90.0)
    publishAi(3, aiOnly("ALPHA"))
    sql("ALTER TABLE ai_finding DROP COLUMN negated")
    val figures = running()

    val broken = figures()
    broken.ai.map(a => (a.read, a.line)) shouldBe Some(
      (false, "The AI reading could not be read, so it is not known what the AI found.")
    )
    (broken.count, broken.top.map(_.term).head, broken.top.flatMap(_.ai)) shouldBe (4L, "ALPHA", Nil)

    sql("ALTER TABLE ai_finding ADD negated BOOLEAN")
    figures().ai.map(a => (a.read, a.unchecked)) shouldBe Some((true, 1L))
  }

  it should "read the figures again after an answer about the AI's finding" in {
    sql("CREATE TABLE publish_state (table_name VARCHAR, published_at TIMESTAMP)")
    unlabeled("6809", "ALPHA", 90.0)
    publishAi(3, aiOnly("ALPHA"))
    val figures = running()
    figures().ai.map(_.unchecked) shouldBe Some(1L)
    decide("ALPHA", "confirm")
    val answered = figures()
    (answered.ai.map(_.unchecked), answered.top.head.ai) shouldBe (Some(0L), Some("confirm"))
  }

  it should "load the marks on the page and link to the signals that need a check" in {
    def web(name: String): String =
      new String(getClass.getResourceAsStream(s"/web/$name").readAllBytes(), UTF_8)
    val html = web("index.html")
    html should include("css/ai.css")
    html.indexOf("js/ai.js") should (be > 0 and be < html.indexOf("js/today.js"))
    web("signals.html").indexOf("js/ai.js") should be > 0
    web("js/today.js") should include("signals.html?ai=check")
  }

  behavior of "what changed since yesterday"

  /** A day on which every part can be read, the feed and the matching ran, and nothing is new. */
  private def quietDay(): Unit =
    publishRecalls()
    Routes.ensureTables.transact(xa).unsafeRunSync()
    sql("""INSERT INTO recall_notice VALUES ('D-1', NULL, 'Class I', 'Ongoing', 'r', 'p', 'c', 'f',
          DATE '2026-12-28', 'u', 0, 0, TRUE, FALSE)""")
    sql("""INSERT INTO job_run (name, ran_at, ok, message) VALUES
          ('recall-feed', TIMESTAMP '2026-12-31 05:00:00', TRUE, 'ok'),
          ('alerts', TIMESTAMP '2026-12-31 06:55:00', TRUE, 'ok')""")

  private def stageRuns(days: String*): Unit =
    days.foreach(d =>
      sql(s"INSERT INTO run_metrics (run_id, stage) VALUES ('$d-060000-abc', 'changes.events')")
    )

  it should "say nothing changed, and since when" in {
    quietDay()
    // the update of yesterday found nothing after the one before it
    stageRuns("20261230", "20261231")
    val read = page()
    read.answers.changes shouldBe "Nothing changed since 2026-12-30."
    read.changes.map(c => (c.checked, c.since, c.counts)) shouldBe
      Some((Some("2026-12-31"), Some("2026-12-30"), Nil))
    read.changes.map(_.line) shouldBe
      Some("Signals, labels and recall data: nothing changed since 2026-12-30.")
    read.recallNews shouldBe Some(RecallNews(0, Nil, Some("2026-12-31T06:55")))
    read.newNotices shouldBe Some(NoticeFigures(0, Nil))
    read.yesterday shouldBe "2026-12-30T07:00"
  }

  it should "give an older update its date and not count it as new" in {
    quietDay()
    val read = page()
    read.changes.map(c => (c.checked, c.counts.map(k => k.kind -> k.count))) shouldBe
      Some((Some("2026-12-07"), List("new_signal" -> 1, "label_updated" -> 1)))
    read.changes.map(_.line) shouldBe Some(
      "Signals, labels and recall data: no newer change is recorded since 2026-12-07. " +
        "The update of that day found:"
    )
    read.answers.changes shouldBe "Nothing changed since 2026-12-30."
  }

  it should "list what the newest update found, with the drug and the reaction" in {
    quietDay()
    sql("""INSERT INTO change_event VALUES
          (DATE '2026-12-31', 'new_signal', '6809|LACTIC ACIDOSIS', '6809', NULL, '5.5'),
          (DATE '2026-12-31', 'recall_closed', 'D-1', NULL, 'Ongoing', 'Terminated')""")
    stageRuns("20261224", "20261231")
    val read = page()
    read.changes.map(_.items.map(i => (i.kind, i.drug, i.reaction, i.key))) shouldBe Some(
      List(
        ("new_signal", Some("metformin"), Some("Lactic acidosis"), "6809|LACTIC ACIDOSIS"),
        ("recall_closed", None, None, "D-1")
      )
    )
    read.changes.map(_.line) shouldBe Some(
      "Signals, labels and recall data: the data update of 2026-12-31 found, compared with 2026-12-24:"
    )
    read.answers.changes shouldBe "Since 2026-12-30: 2 changes in the data update."
  }

  it should "list the recall alerts of the last day, not older ones and not the grouped one" in {
    quietDay()
    sql("""INSERT INTO alert (alert_id, kind, object_key, classification, title, detail, raised_at, due_at,
             recall_number, answer) VALUES
          ('new', 'recall', 'D-1', 'Class II', 'Heparin', 'why', TIMESTAMP '2026-12-30 08:00:00',
           TIMESTAMP '2027-01-02 00:00:00', 'D-1', 'affected'),
          ('again', 'recall', 'D-2:new:ab', 'Class I', 'Cisplatin',
           'New stock since the last decision. why', TIMESTAMP '2026-12-31 01:00:00',
           TIMESTAMP '2027-01-02 00:00:00', 'D-2', 'cannot_tell'),
          ('old', 'recall', 'D-3', 'Class I', 'old', 'why', TIMESTAMP '2026-12-30 06:00:00',
           TIMESTAMP '2027-01-02 00:00:00', 'D-3', 'affected'),
          ('grouped', 'backlog', 'backlog:x', 'Class I', 'Older', 'why', TIMESTAMP '2026-12-31 01:00:00',
           TIMESTAMP '2027-01-02 00:00:00', NULL, 'cannot_tell')""")
    val read = page()
    read.recallNews.map(n => (n.count, n.items.map(i => (i.recallNumber, i.what)))) shouldBe Some(
      (2, List("D-2" -> "New stock since the last decision", "D-1" -> "First seen"))
    )
    read.answers.changes shouldBe "Since 2026-12-30: 2 recall alerts."
  }

  it should "list the early notices first seen in the last day" in {
    quietDay()
    sql(
      """INSERT INTO early_notice VALUES
          ('https://a', 'seen today', 'c', NULL, TIMESTAMP '2026-12-29 00:00:00', NULL,
           TIMESTAMP '2026-12-30 09:00:00'),
          ('https://b', 'seen before', 'c', NULL, TIMESTAMP '2026-12-29 00:00:00', NULL,
           TIMESTAMP '2026-12-29 09:00:00')"""
    )
    val read = page()
    read.newNotices.map(n => (n.count, n.latest.map(_.title))) shouldBe Some((1, List("seen today")))
    read.earlyNotices.map(_.count) shouldBe Some(2)
    read.answers.changes shouldBe "Since 2026-12-30: 1 early notice."
  }

  it should "not say nothing changed when new recalls were not checked" in {
    quietDay()
    sql("DELETE FROM job_run WHERE name = 'alerts'")
    page().answers.changes shouldBe
      "Not known: new recalls have not been checked since this installation started."
    sql("""INSERT INTO job_run (name, ran_at, ok, message) VALUES
          ('alerts', TIMESTAMP '2026-12-20 06:00:00', TRUE, 'ok')""")
    page().answers.changes shouldBe "Not known: new recalls have not been checked since 2026-12-20."
  }

  it should "leave out only the part that fails, and say so" in {
    quietDay()
    sql("ALTER TABLE change_event DROP COLUMN after_value")
    val noData = page()
    noData.changes shouldBe None
    noData.recallNews.map(_.count) shouldBe Some(0)
    noData.signals.map(_.count) shouldBe Some(3L)
    noData.answers.changes shouldBe
      "Part of this could not be read, so it is not known whether anything changed."

    sql("ALTER TABLE alert DROP COLUMN detail")
    sql("ALTER TABLE early_notice DROP COLUMN first_seen_at")
    val none = page()
    (none.recallNews, none.newNotices, none.earlyNotices) shouldBe (None, None, None)
    none.alerts should not be empty
    none.freshness.newestReport should not be empty
  }

  behavior of "the home page"

  it should "answer a viewer with the same three questions" in {
    val site = new Site
    val admin = site.setUp()
    val viewer = site.add(admin, "vera", "viewer")._2
    val protectedApp = site.signIn
      .protect(site.signIn.routes <+> HomeRoutes.routes(site.transactor, clock, affected))
      .orNotFound
    val request = Request[IO](Method.GET, Uri.unsafeFromString("/api/home"))
    val response = protectedApp
      .run(from(request.addCookie("medsignal_session", viewer), Local))
      .unsafeRunSync()
    response.status shouldBe Status.Ok
    val read = decode[HomePage](response.as[String].unsafeRunSync()).fold(e => fail(e.toString), identity)
    read.answers.signals should not be empty
    read.answers.changes should not be empty
    protectedApp.run(from(request, Local)).unsafeRunSync().status shouldBe Status.Unauthorized
  }

  it should "put what is overdue above the three questions, which keep their order" in {
    val html = new String(getClass.getResourceAsStream("/web/index.html").readAllBytes(), UTF_8)
    val at = List("stale", "overdue", "signals-h", "recalls-h", "changes-h", "check-h", "setup")
      .map(id => html.indexOf(s"id=\"$id\""))
    at.foreach(_ should be > 0)
    at shouldBe at.sorted
    html should include("Reported, but not found on the label")
    html should include("Active recalls")
    html should include("What changed since yesterday")
  }
