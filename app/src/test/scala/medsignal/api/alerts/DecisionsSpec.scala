package medsignal.api.alerts

import java.time.{Clock, Instant, LocalDate, ZoneOffset}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.Json
import io.circe.syntax.*
import medsignal.api.Routes
import medsignal.api.home.{HomePage, HomeRoutes}
import medsignal.api.purchases.{PurchaseRoutes, SiteImpact}
import medsignal.api.recall.{CaseDetail, CaseRoutes, StepRequest}
import medsignal.api.reports.{ReportRoutes, ReportSettings}
import medsignal.api.site.UploadRequest
import org.http4s.circe.*
import org.http4s.{HttpRoutes, Method, Request, Status, Uri}

/** A decision, then something newer than it: real tables, real matching, a clock that moves. */
class DecisionsSpec extends AlertSpecBase:

  Routes.ensureTables.transact(xa).unsafeRunSync()

  // Monday 2027-01-04 08:00 UTC
  private val monday = Instant.parse("2027-01-04T08:00:00Z")
  private val Today = LocalDate.of(2027, 1, 8)

  private def clock(hours: Double): Clock =
    Clock.fixed(monday.plusSeconds((hours * 3600).toLong), ZoneOffset.UTC)

  private def start(): Unit =
    reset()
    List("recall_code", "recall_seen", "alert_evidence", "purchase", "purchase_upload", "pull_task")
      .foreach(t => sql(s"DELETE FROM $t"))
    sql(
      """INSERT INTO recall_notice VALUES ('D-0001-2027', NULL, 'Class I', 'Ongoing', 'Particles', 'Drug X 5 mg',
          'Lots A1234, B5678', 'Acme', DATE '2026-12-28', 'u', 1, 2, FALSE, FALSE)"""
    )
    sql("""INSERT INTO recall_code VALUES
          ('D-0001-2027', 'ndc11', '12345067890', NULL, 'product_description', '12345-0678-90', 0),
          ('D-0001-2027', 'lot', 'A1234', NULL, 'code_info', 'A1234', 5),
          ('D-0001-2027', 'lot', 'B5678', NULL, 'code_info', 'B5678', 12)""")

  private def call(routes: HttpRoutes[IO], method: Method, path: String, body: Json = Json.Null): Json =
    val request = Request[IO](method, Uri.unsafeFromString(path))
    val response =
      routes.orNotFound.run(if body.isNull then request else request.withEntity(body)).unsafeRunSync()
    response.status.isSuccess shouldBe true
    response.as[Json].unsafeRunSync()

  private def upload(lot: String, hours: Double, name: String = "drug.csv"): Unit =
    val csv = s"NDC,Description,Lot,Invoice Date\n12345-0678-90,Drug X,$lot,2026-11-02\n"
    call(
      PurchaseRoutes.routes(xa, clock(hours)),
      Method.POST,
      "/api/purchases",
      UploadRequest("zb", name, csv).asJson
    )
    ()

  private def record(step: String, hours: Double, assessment: Option[String] = None): Unit =
    call(
      CaseRoutes.routes(xa, clock(hours)),
      Method.POST,
      "/api/cases/D-0001-2027/steps",
      StepRequest(step, assessment, Some("checked"), "dana").asJson
    )
    ()

  private def job(hours: Double): Unit =
    val source = SiteImpact.concerns(Today).map(_.map(_.recall))
    AlertJob.runWith(xa, source, clock(hours), allowAll, None).unsafeRunSync()
    ()

  private def home(hours: Double): HomePage =
    val impact = SiteImpact.concerns(Today)
    as[HomePage](call(HomeRoutes.routes(xa, clock(hours), impact), Method.GET, "/api/home"))

  private def urgent(hours: Double): List[(String, Option[String])] =
    home(hours).recalls.get.urgent.map(u => (u.recallNumber, u.news))

  private def news(hours: Double): List[String] =
    as[CaseDetail](call(CaseRoutes.routes(xa, clock(hours)), Method.GET, "/api/cases/D-0001-2027")).newSince

  private def waiting(hours: Double): List[AlertView] =
    list("open", hours + 96).filter(a => a.state == "open" || a.state == "overdue")

  behavior of "a decision on a recall"

  it should "open again when a recalled lot is uploaded after it was assessed not us" in {
    start()
    upload("Z9999", 0)
    record("assess", 1, Some("not_us"))
    job(2)
    list("all") shouldBe empty
    upload("A1234", 96) // Friday
    urgent(96.1) shouldBe List(("D-0001-2027", Some(Decisions.NewStock)))
    news(96.1) shouldBe List(Decisions.NewStock)
    job(97)
    job(98)
    job(99)
    val all = list("all", 99)
    all.map(a => (a.recallNumber, a.state)) shouldBe List((Some("D-0001-2027"), "open"))
    all.head.detail should include(Decisions.NewStock)
  }

  it should "not reopen for the same file again or for lines judged before" in {
    start()
    upload("A1234", 0)
    job(0.5)
    record("assess", 1, Some("not_us"))
    upload("A1234", 2)
    upload("A1234", 3, "again.csv")
    job(4)
    job(5)
    list("all", 5) should have size 1
    waiting(5) shouldBe empty
    urgent(5) shouldBe empty
    news(5) shouldBe empty
  }

  it should "raise once for new affected stock after an affected recall was judged, and rest once judged again" in {
    start()
    upload("A1234", 0)
    job(0.5)
    record("assess", 1, Some("not_us"))
    upload("B5678", 2)
    job(3)
    job(4)
    list("all", 4) should have size 2
    waiting(4) should have size 1
    record("assess", 5, Some("not_us"))
    urgent(6) shouldBe empty
    job(6)
    list("all", 6) should have size 2
    waiting(6) shouldBe empty
  }

  it should "count a case step as the acknowledgement, at once, with no escalation" in {
    start()
    upload("A1234", 0)
    job(0.5)
    record("assess", 1, Some("affects_us"))
    val a = list("open", 1).head
    (a.state, a.acknowledgedBy, a.acknowledgedAt) shouldBe
      ("acknowledged", Some("dana"), Some("2027-01-04T09:00"))
    send(Method.GET, "/api/alerts/count", hours = 200)._2.hcursor.get[Int]("open") shouldBe Right(0)
    job(200)
    list("open", 200).head.events.map(_.step) should not contain "escalated"
    val report = call(
      ReportRoutes.routes(xa, clock(300), ReportSettings.load()),
      Method.GET,
      "/api/reports/recall/D-0001-2027"
    ).noSpaces
    report should include("dana, ")
  }

  it should "resolve the alert in the closer's name when the case is closed, and open again for new stock" in {
    start()
    upload("A1234", 0)
    job(0.5)
    record("assess", 1, Some("affects_us"))
    record("close", 2)
    list("open", 2) shouldBe empty
    val a = list("all", 2).head
    (a.state, a.events.find(_.step == "resolved").map(_.user)) shouldBe ("resolved", Some("dana"))
    urgent(2) shouldBe empty
    upload("B5678", 3)
    urgent(3.1) shouldBe List(("D-0001-2027", Some(Decisions.NewStock)))
    job(4)
    job(5)
    waiting(5) should have size 1
    list("all", 5) should have size 2
  }

  it should "open again when FDA reopens the recall" in {
    start()
    upload("A1234", 0)
    job(0.5)
    record("assess", 1, Some("affects_us"))
    record("close", 2)
    sql("UPDATE recall_notice SET status = 'Terminated'")
    job(3)
    sql("UPDATE recall_notice SET status = 'Ongoing'")
    urgent(4) shouldBe List(("D-0001-2027", Some(Decisions.Reopened)))
    job(4)
    job(5)
    waiting(5).map(_.detail.contains(Decisions.Reopened)) shouldBe List(true)
  }

  it should "open again when the recall's text changes" in {
    start()
    upload("A1234", 0)
    job(0.5)
    record("assess", 1, Some("not_us"))
    sql("UPDATE recall_notice SET code_text = 'Lots A1234, B5678, C9012'")
    urgent(2) shouldBe List(("D-0001-2027", Some(Decisions.Changed)))
    job(2)
    job(3)
    waiting(3) should have size 1
  }

  it should "show an alert for a recall already being worked as acknowledged" in {
    start()
    upload("A1234", 0)
    record("assess", 1, Some("affects_us"))
    job(2)
    list("open", 2).map(a => (a.state, a.acknowledgedBy)) shouldBe List(("acknowledged", Some("dana")))
  }
