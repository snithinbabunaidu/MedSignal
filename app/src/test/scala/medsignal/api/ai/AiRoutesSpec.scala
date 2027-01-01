package medsignal.api.ai

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.Json
import io.circe.syntax.*
import medsignal.api.{ApiSpecBase, DrugDetail, SignalRow}
import medsignal.api.auth.{Identity, Role}
import org.http4s.*
import org.http4s.circe.*

class AiRoutesSpec extends ApiSpecBase:

  AiRoutes.ensureTables.transact(xa).unsafeRunSync()

  private val pharmacist = Identity("u-1", "Priya Nair", Role.Pharmacist)

  private def drug(rxcui: String): DrugReading = as[DrugReading](get(s"/api/ai/drugs/$rxcui")._2)

  private def finding(rxcui: String, term: String): FindingView =
    drug(rxcui).findings.find(_.finding.term == term).getOrElse(fail(s"no finding $term"))

  private def list: ReviewList = as[ReviewList](get("/api/ai/signals")._2)

  private def waiting: List[String] = list.waiting.map(_.row.signal.term)

  private def post(body: Json, who: Option[Identity] = Some(pharmacist)): (Status, Json) =
    val plain = Request[IO](Method.POST, Uri.unsafeFromString("/api/ai/decisions")).withEntity(body)
    call(who.fold(plain)(plain.withAttribute(Identity.key, _)))

  private def body(
      rxcui: String,
      term: String,
      decision: String,
      key: String,
      note: Option[String] = None
  ): Json =
    DecisionRequest(rxcui, term, decision, note, key).asJson

  private def decide(rxcui: String, term: String, decision: String): ReviewDecision =
    val (status, json) = post(body(rxcui, term, decision, finding(rxcui, term).key))
    status shouldBe Status.Created
    as[ReviewDecision](json)

  private def decisions: Long =
    sql"SELECT COUNT(*) FROM ai_review_event".query[Long].unique.transact(xa).unsafeRunSync()

  behavior of "the AI reading before the pipeline publishes it"

  it should "answer that there is none, on every page" in {
    get("/api/ai/drugs/1373458")._1 shouldBe Status.Ok
    drug("1373458") shouldBe DrugReading(available = false, None, Nil)
    list shouldBe ReviewList(available = false, Nil, Nil)
    val health = as[ReadingHealth](get("/api/ai/health")._2)
    (health.available, health.summary.labels, health.scores) shouldBe ((false, 0, Nil))
    post(body("1373458", "KETOACIDOSIS", "confirm", "x"))._1 shouldBe Status.ServiceUnavailable
  }

  it should "still answer that there is none while the tables are empty" in {
    AiTables.run(xa, AiTables.create)
    list.available shouldBe false
    drug("1373458").available shouldBe false
  }

  behavior of "the findings of a drug"

  it should "give each comparison, and say which need a check" in {
    AiTables.run(xa, AiTables.publish.drop(AiTables.create.size))
    val both = drug("1373458")
    both.available shouldBe true
    both.label.map(_.state) shouldBe Some("full")
    both.findings.map(f => (f.finding.term, f.finding.comparison, f.needsCheck)) shouldBe List(
      ("FOURNIER'S GANGRENE", "ai_only", true),
      ("KETOACIDOSIS", "both", false)
    )
    val quoted = both.findings.head.finding
    quoted.passage shouldBe Some(AiTables.GangreneQuote)
    (quoted.startOffset, quoted.endOffset) shouldBe
      ((Some(AiTables.SectionOffset), Some(AiTables.SectionOffset + AiTables.GangreneQuote.length)))
    drug("6809").findings.map(f => (f.finding.comparison, f.needsCheck)) shouldBe
      List(("rules_only", true), ("negation_differs", true))
  }

  it should "judge the rules' passage where only the rules found the reaction" in {
    val only = finding("6809", "LACTIC ACIDOSIS").finding
    only.passage shouldBe Some("Lactic acidosis has resulted in death.")
    (only.startOffset, only.endOffset) shouldBe ((None, None))
  }

  it should "say how much of each label was read" in {
    drug("6809").label.map(v => (v.state, v.read.sectionsRead, v.read.sectionsTotal)) shouldBe
      Some(("part", 3, 4))
    drug("1488564").label.map(_.state) shouldBe Some("none")
    drug("1488564").findings shouldBe Nil
    drug("999").label shouldBe None
  }

  behavior of "the signals waiting for a decision"

  it should "list the differences in rank order, and not the agreements" in {
    waiting shouldBe List("LACTIC ACIDOSIS", "FOURNIER'S GANGRENE", "PANCREATITIS")
    list.decided shouldBe Nil
    val ranked = as[List[SignalRow]](get("/api/signals?queue=all")._2).map(_.signal.term)
    waiting shouldBe ranked.filter(waiting.contains)
  }

  behavior of "POST /api/ai/decisions"

  it should "record the signed-in name, whatever the body says" in {
    val sent =
      body("1373458", "fournier's gangrene ", "confirm", finding("1373458", "FOURNIER'S GANGRENE").key)
        .deepMerge(Json.obj("user" -> Json.fromString("someone else")))
    val (status, json) = post(sent)
    status shouldBe Status.Created
    val stored = as[ReviewDecision](json)
    (stored.user, stored.term, stored.version) shouldBe (("Priya Nair", "FOURNIER'S GANGRENE", 7))
    sql"SELECT user_name, set_id, version, model, prompt_version, comparison FROM ai_review_event"
      .query[(String, String, Int, String, Int, String)]
      .unique
      .transact(xa)
      .unsafeRunSync() shouldBe (("Priya Nair", "set-can", 7, "reader-model", 1, "ai_only"))
  }

  it should "leave the signal as it was, and show who decided" in {
    val signal = as[DrugDetail](get("/api/drugs/1373458")._2).signals
      .find(_.term == "FOURNIER'S GANGRENE")
      .get
    (signal.labeledStatus, signal.triageStatus) shouldBe (("unlabeled", "open"))
    as[List[SignalRow]](get("/api/signals?labeled=unlabeled")._2).map(_.signal.term) should contain(
      "FOURNIER'S GANGRENE"
    )
    val view = finding("1373458", "FOURNIER'S GANGRENE")
    view.needsCheck shouldBe false
    view.standing.map(d => (d.decision, d.user)) shouldBe Some(("confirm", "Priya Nair"))
    waiting shouldBe List("LACTIC ACIDOSIS", "PANCREATITIS")
    list.decided.map(d => (d.term, d.decision, d.user)) shouldBe
      List(("FOURNIER'S GANGRENE", "confirm", "Priya Nair"))
  }

  it should "add a new event for a changed answer and keep the old one" in {
    decide("1373458", "FOURNIER'S GANGRENE", "reject")
    val view = finding("1373458", "FOURNIER'S GANGRENE")
    view.standing.map(_.decision) shouldBe Some("reject")
    view.history.map(_.decision) shouldBe List("reject", "confirm")
    decisions shouldBe 2
  }

  it should "cover only the label version and the quote it was made on" in {
    def now = finding("1373458", "FOURNIER'S GANGRENE")
    def change(set: String): Unit =
      sql(s"UPDATE ai_finding SET $set WHERE rxcui = '1373458' AND term = 'FOURNIER''S GANGRENE'")

    change("model = 'another-model'")
    now.needsCheck shouldBe false
    change("version = 8")
    (now.needsCheck, now.standing, now.history.size) shouldBe ((true, None, 2))
    waiting should contain("FOURNIER'S GANGRENE")
    change("version = 7")
    now.needsCheck shouldBe false
    change(
      "passage = 'Fournier''s gangrene has been reported after marketing.', start_offset = 0, end_offset = 19"
    )
    now.needsCheck shouldBe true
    decide("1373458", "FOURNIER'S GANGRENE", "confirm")
    now.needsCheck shouldBe false
    change("end_offset = 8")
    now.needsCheck shouldBe true
  }

  it should "refuse an answer to a reading that has changed since it was shown" in {
    val before = decisions
    val shown = finding("6809", "PANCREATITIS").key
    sql("UPDATE ai_finding SET version = 13 WHERE rxcui = '6809' AND term = 'PANCREATITIS'")
    post(body("6809", "PANCREATITIS", "confirm", shown))._1 shouldBe Status.Conflict
    decisions shouldBe before
  }

  it should "refuse what cannot be decided" in {
    val before = decisions
    val agreed = finding("1373458", "KETOACIDOSIS").key
    post(body("1373458", "KETOACIDOSIS", "confirm", agreed))._1 shouldBe Status.BadRequest
    post(body("1373458", "NAUSEA", "confirm", "x"))._1 shouldBe Status.NotFound
    val key = finding("6809", "LACTIC ACIDOSIS").key
    post(body("6809", "LACTIC ACIDOSIS", "dismiss", key))._1 shouldBe Status.BadRequest
    post(body("6809", "LACTIC ACIDOSIS", "confirm", " "))._1 shouldBe Status.BadRequest
    post(body("6809", "LACTIC ACIDOSIS", "confirm", key, Some("n" * 2001)))._1 shouldBe Status.BadRequest
    post(Json.obj("rxcui" -> Json.fromString("6809")))._1 shouldBe Status.BadRequest
    post(body("6809", "LACTIC ACIDOSIS", "confirm", key), who = None)._1 shouldBe Status.Unauthorized
    decisions shouldBe before
  }

  behavior of "a passage that holds HTML"

  it should "travel as plain JSON text" in {
    val markup = "<img src=x onerror=alert(1)> rash <script>alert(2)</script>"
    sql(
      s"UPDATE ai_finding SET passage = '$markup', start_offset = 29, end_offset = 33 " +
        "WHERE rxcui = '6809' AND term = 'PANCREATITIS'"
    )
    val response = app
      .run(Request[IO](Method.GET, Uri.unsafeFromString("/api/ai/drugs/6809")))
      .unsafeRunSync()
    response.contentType.map(_.mediaType) shouldBe Some(MediaType.application.json)
    finding("6809", "PANCREATITIS").finding.passage shouldBe Some(markup)
  }

  it should "only ever be put on the page as text" in {
    List("ai.js", "drug.js", "signals.js", "health.js", "highlight.js").foreach { name =>
      val script = new String(getClass.getResourceAsStream(s"/web/js/$name").readAllBytes(), "UTF-8")
      withClue(name) {
        List("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write").foreach { unsafe =>
          script should not include unsafe
        }
      }
    }
  }

  behavior of "GET /api/ai/health"

  it should "count what was read and give the scores" in {
    val health = as[ReadingHealth](get("/api/ai/health")._2)
    health.available shouldBe true
    val s = health.summary
    (s.labels, s.full, s.partly, s.unread) shouldBe ((3, 1, 1, 1))
    (s.sectionsRead, s.sectionsTotal, s.sectionsFailed, s.claims, s.quotesMissing) shouldBe
      ((6L, 9L, 1L, 36L, 3L))
    s.models shouldBe List("reader-model, prompt version 1")
    health.scores.map(x => (x.checkedSet, x.precision, x.recall)) shouldBe
      List(("checked", Some(0.9), Some(0.75)))
  }

  it should "work before any score is published" in {
    sql("DROP TABLE ai_score")
    val health = as[ReadingHealth](get("/api/ai/health")._2)
    (health.available, health.scores) shouldBe ((true, Nil))
  }
