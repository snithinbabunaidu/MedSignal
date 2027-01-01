package medsignal.api.pulls

import java.time.{Clock, Instant, ZoneOffset}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.implicits.*
import io.circe.Json
import medsignal.api.ApiSpecBase
import medsignal.api.auth.{Identity, Role}
import medsignal.api.recall.{CaseDetail, CaseRoutes, CaseSummary}
import org.http4s.circe.*
import org.http4s.{Method, Request, Status, Uri}

class PullRoutesSpec extends ApiSpecBase:

  publishRecalls()
  PullRoutes.ensureTables.transact(xa).unsafeRunSync()
  PullRoutes.ensureTables.transact(xa).unsafeRunSync() // twice: it must be idempotent

  private def recall(number: String): Unit =
    sql(s"""INSERT INTO recall_notice VALUES ('$number', NULL, 'Class I', 'Ongoing', 'r', 'p', 'Lot A1', 'f',
          DATE '2026-01-01', 'u', 0, 1, FALSE, FALSE)""")

  private def request(path: String, body: (String, Json)*): Request[IO] =
    Request[IO](Method.POST, Uri.unsafeFromString(path)).withEntity(Json.obj(body*))

  private def post(path: String, body: (String, Json)*): (Status, Json) = call(request(path, body*))

  private def str(s: String) = Json.fromString(s)
  private def num(n: Int) = Json.fromInt(n)
  private val by = "user" -> str("zb")

  private def unit(name: String): String =
    as[HospitalUnit](post("/api/units", "name" -> str(name), by)._2).unitId

  private def step(number: String, step: String, more: (String, Json)*): (Status, Json) =
    post(s"/api/cases/$number/steps", (Seq("step" -> str(step), by) ++ more)*)

  private def assess(number: String, as_ : String = "affects_us"): Unit =
    step(number, "assess", "assessment" -> str(as_))._1 shouldBe Status.Created

  private def ask(number: String, units: List[String], more: (String, Json)*): (Status, Json) =
    post(
      "/api/pulls",
      (Seq("recall" -> str(number), "units" -> Json.arr(units.map(str)*), by) ++ more)*
    )

  private def confirm(task: Long, quantity: Int, user: String = "nurse"): (Status, Json) =
    post(s"/api/pulls/$task/confirm", "quantity" -> num(quantity), "user" -> str(user))

  private def detail(number: String): CaseDetail = as[CaseDetail](get(s"/api/cases/$number")._2)

  private def steps(number: String): List[String] = detail(number).events.map(_.step)

  private def error(response: (Status, Json)): String =
    response._2.hcursor.get[String]("error").getOrElse("")

  private lazy val icu = unit("ICU")
  private lazy val ed = unit("ED")

  behavior of "units"

  it should "be added, renamed and turned off by new rows, and refuse two of a name" in {
    (icu, ed) shouldBe ((icu, ed))
    post("/api/units", "name" -> str("icu"), by)._1 shouldBe Status.Conflict
    post("/api/units", "name" -> str(" "), by)._1 shouldBe Status.BadRequest
    post("/api/units", "name" -> str("OR"), "user" -> str(""))._1 shouldBe Status.BadRequest
    val or = unit("OR")
    post("/api/units", "unitId" -> str(or), "name" -> str("Theatre"), by)._1 shouldBe Status.Ok
    post("/api/units", "unitId" -> str(or), "active" -> Json.False, by)._1 shouldBe Status.Ok
    post("/api/units", "unitId" -> str("nope"), "name" -> str("x"), by)._1 shouldBe Status.NotFound
    val units = as[List[HospitalUnit]](get("/api/units")._2)
    units.map(u => (u.name, u.active)) shouldBe List(("ED", true), ("ICU", true), ("Theatre", false))
    // the three rows of the theatre are all kept
    sql"SELECT COUNT(*) FROM unit_event WHERE unit_id = $or"
      .query[Int]
      .unique
      .transact(xa)
      .unsafeRunSync() shouldBe 3
  }

  behavior of "pull requests"

  it should "need an assessed case and record what was asked in its history" in {
    recall("D-1")
    ask("D-1", List(icu, ed))._1 shouldBe Status.Conflict
    assess("D-1")
    ask("D-9", List(icu))._1 shouldBe Status.NotFound
    ask("D-1", Nil)._1 shouldBe Status.BadRequest
    ask("D-1", List("nope"))._1 shouldBe Status.BadRequest
    ask("D-1", List(icu), "dueHours" -> num(0))._1 shouldBe Status.BadRequest
    val (status, body) = ask("D-1", List(icu, ed), "note" -> str("check the crash cart"))
    status shouldBe Status.Created
    val started = as[PullStarted](body)
    started.tasks.map(t => (t.unitName, t.state, t.askNote)) shouldBe
      List(("ICU", "waiting", Some("check the crash cart")), ("ED", "waiting", Some("check the crash cart")))
    steps("D-1") shouldBe List("assess", "ask")
    detail("D-1").pulls shouldBe PullSummary(2, 0, 2, 0, 0, 0L)
    ask("D-1", List(icu))._1 shouldBe Status.Conflict
  }

  it should "confirm once, record one pull step, and say who confirmed" in {
    val tasks = as[List[PullTask]](get("/api/pulls?recall=D-1")._2)
    post(s"/api/pulls/${tasks.head.taskId}/confirm", "user" -> str("n"))._1 shouldBe Status.BadRequest
    confirm(tasks.head.taskId, -1)._1 shouldBe Status.BadRequest
    confirm(999999, 1)._1 shouldBe Status.NotFound
    confirm(tasks.head.taskId, 4)._1 shouldBe Status.Created
    val again = confirm(tasks.head.taskId, 4, "other")
    again._1 shouldBe Status.Conflict
    error(again) should (include("nurse") and include("4 removed") and include("UTC"))
    confirm(tasks(1).taskId, 2)._1 shouldBe Status.Created
    steps("D-1") shouldBe List("assess", "ask", "pull")
    detail("D-1").pulls shouldBe PullSummary(2, 2, 0, 0, 0, 6L)
    as[List[PullTask]](get("/api/pulls?recall=D-1")._2) shouldBe empty
    as[List[PullTask]](get("/api/pulls?recall=D-1&state=all")._2) should have size 2
    get("/api/pulls?state=some")._1 shouldBe Status.BadRequest
    as[List[CaseSummary]](get("/api/cases")._2).find(_.recallNumber == "D-1").map(_.pulls.removed) shouldBe
      Some(6L)
  }

  it should "record no pull step when none was found, and want a note to close while waiting" in {
    recall("D-2")
    assess("D-2")
    val tasks = as[PullStarted](ask("D-2", List(icu, ed))._2).tasks
    confirm(tasks.head.taskId, 0)._1 shouldBe Status.Created
    steps("D-2") shouldBe List("assess", "ask")
    detail("D-2").closeNeedsNote shouldBe true
    val refused = step("D-2", "close")
    refused._1 shouldBe Status.Conflict
    error(refused) should include("1 unit has")
    step("D-2", "close", "note" -> str("ED is shut"))._1 shouldBe Status.Created
    // a late count is still kept, but a closed case gets no new step
    confirm(tasks(1).taskId, 5)._1 shouldBe Status.Created
    steps("D-2") shouldBe List("assess", "ask", "close")
  }

  it should "cancel with a reason, allow asking again, and withdraw a wrong count" in {
    recall("D-3")
    assess("D-3")
    val first = as[PullStarted](ask("D-3", List(icu))._2).tasks.head
    post(s"/api/pulls/${first.taskId}/cancel", by)._1 shouldBe Status.BadRequest
    post(s"/api/pulls/${first.taskId}/cancel", "reason" -> str("wrong unit"), by)._1 shouldBe Status.Created
    post(s"/api/pulls/${first.taskId}/cancel", "reason" -> str("again"), by)._1 shouldBe Status.Conflict
    error(confirm(first.taskId, 1)) should include("wrong unit")
    val second = as[PullStarted](ask("D-3", List(icu))._2).tasks.head
    confirm(second.taskId, 40)._1 shouldBe Status.Created
    val withdrawn =
      post(s"/api/pulls/${second.taskId}/cancel", "reason" -> str("typed 40 for 4"), by)
    withdrawn._1 shouldBe Status.Created
    as[PullTask](withdrawn._2).events.map(_.step) shouldBe List("confirmed", "cancelled")
    detail("D-3").pulls shouldBe PullSummary(0, 0, 0, 0, 1, 0L)
    ask("D-3", List(icu))._1 shouldBe Status.Created
  }

  it should "show a request as overdue once its time has passed" in {
    val later = Clock.fixed(Instant.parse("2100-01-01T00:00:00Z"), ZoneOffset.UTC)
    val response = PullRoutes
      .routes(xa, later)
      .orNotFound
      .run(Request[IO](Method.GET, Uri.unsafeFromString("/api/pulls?recall=D-3")))
      .flatMap(_.as[Json])
      .unsafeRunSync()
    as[List[PullTask]](response).map(_.state) shouldBe List("overdue")
  }

  it should "record the signed-in name over a typed one, whatever the role" in {
    val task = as[List[PullTask]](get("/api/pulls?recall=D-3")._2).head
    val signedIn = request(s"/api/pulls/${task.taskId}/confirm", "quantity" -> num(1), "user" -> str("fake"))
      .withAttribute(Identity.key, Identity("u1", "Nia Nurse", Role.Viewer))
    val (status, body) = call(signedIn)
    status shouldBe Status.Created
    as[PullTask](body).doneBy shouldBe Some("Nia Nurse")
  }

  behavior of "requests made at the same moment"

  private def together(requests: List[Request[IO]]): List[Status] =
    requests.parTraverse(app.run(_).map(_.status)).unsafeRunSync()

  it should "accept one of many confirmations of a task" in {
    recall("D-4")
    assess("D-4")
    val task = as[PullStarted](ask("D-4", List(icu))._2).tasks.head
    val statuses = together(
      List.tabulate(12)(i =>
        request(s"/api/pulls/${task.taskId}/confirm", "quantity" -> num(i + 1), "user" -> str(s"n$i"))
      )
    )
    statuses.count(_ == Status.Created) shouldBe 1
    statuses.count(_ == Status.Conflict) shouldBe 11
    steps("D-4").count(_ == "pull") shouldBe 1
  }

  it should "record one pull step when units confirm together, and ask each unit once" in {
    recall("D-5")
    assess("D-5")
    val more = List.tabulate(8)(i => unit(s"Ward $i"))
    val asks = together(List.fill(6)(request("/api/pulls", "recall" -> str("D-5"), by)))
    asks.count(_ == Status.Created) shouldBe 1
    val tasks = as[List[PullTask]](get("/api/pulls?recall=D-5")._2)
    tasks.map(_.unitId).distinct.size shouldBe tasks.size
    tasks.map(_.unitId) should contain allElementsOf more
    together(
      tasks.map(t => request(s"/api/pulls/${t.taskId}/confirm", "quantity" -> num(1), by))
    ).distinct shouldBe List(Status.Created)
    steps("D-5").count(_ == "pull") shouldBe 1
  }

  it should "never put a pull step after a close that raced it" in {
    (1 to 8).foreach { i =>
      val number = s"R-$i"
      recall(number)
      assess(number)
      val task = as[PullStarted](ask(number, List(icu))._2).tasks.head
      together(
        List(
          request(s"/api/pulls/${task.taskId}/confirm", "quantity" -> num(1), by),
          request(s"/api/cases/$number/steps", "step" -> str("close"), "note" -> str("done"), by)
        )
      ) shouldBe List(Status.Created, Status.Created)
      steps(number).last shouldBe "close"
    }
  }
