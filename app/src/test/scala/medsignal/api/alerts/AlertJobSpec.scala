package medsignal.api.alerts

import io.circe.syntax.*
import medsignal.api.impact.Answer
import org.http4s.{Method, Status}

class AlertJobSpec extends AlertSpecBase:

  behavior of "the alert job"

  it should "alert recent recalls one by one and put the older ones in one backlog alert" in {
    reset()
    val old = (1 to 200).toList.map(i => recall(s"O-$i", "Class II", daysAgo = 31 + i))
    run(recall("N-1", daysAgo = 30) :: old)
    val alerts = list()
    alerts.map(_.kind).sorted shouldBe List("backlog", "recall")
    val backlog = alerts.find(_.kind == "backlog").get
    backlog.detail should include("200 open recalls")
    backlog.detail should include("200 Class II")
    backlog.link shouldBe Some("recalls.html")
  }

  it should "raise nothing twice over repeated runs" in {
    reset()
    val recalls = List(recall("N-1"), recall("O-1", daysAgo = 90))
    (0 to 3).foreach(i => run(recalls, i))
    list("all") should have size 2
  }

  it should "raise a new alert when the class is raised or the answer becomes affected" in {
    reset()
    run(List(recall("N-1", "Class II")))
    run(List(recall("N-1", "Class III")), 1)
    list("all") should have size 1
    run(List(recall("N-1", "Class I")), 2)
    run(List(recall("N-1", "Class I", Answer.Affected)), 3)
    run(List(recall("N-1", "Class I", Answer.Affected)), 4)
    val all = list("all", 4)
    all should have size 3
    all.count(_.state == "resolved") shouldBe 2
    list("open", 4).map(a => (a.classification, a.answer)) shouldBe List(("Class I", Some("affected")))
  }

  it should "give due times by class and escalate once when not acknowledged" in {
    reset()
    val recalls = List(recall("A", "Class I"), recall("B", "Class II"), recall("C", "Not Yet Classified"))
    run(recalls)
    list().map(a => a.recallNumber.get -> a.dueAt.take(16)) shouldBe List(
      "A" -> "2027-01-01T12:00",
      "B" -> "2027-01-02T08:00",
      "C" -> "2027-01-04T08:00"
    )
    run(recalls, 3.9)
    list("open", 3.9).map(_.state).distinct shouldBe List("open")
    run(recalls, 4)
    run(recalls, 5)
    val a = list("open", 5).head
    (a.recallNumber, a.state, a.events.count(_.step == "escalated")) shouldBe (Some("A"), "overdue", 1)
  }

  it should "not escalate an acknowledged alert" in {
    reset()
    run(List(recall("A")))
    val ack = AlertStep("acknowledge", None, None, Some("zb")).asJson
    send(Method.POST, s"/api/alerts/${list().head.alertId}/steps", ack)._1 shouldBe Status.Created
    run(List(recall("A")), 9)
    list("open", 9).head.events.map(_.step) shouldBe List("acknowledged")
  }

  it should "resolve by itself when FDA closes the recall or the case is closed" in {
    reset()
    run(List(recall("F"), recall("K")))
    sql("""INSERT INTO recall_notice VALUES ('F', NULL, 'Class I', 'Terminated', 'r', 'p', 'c', 'f',
          DATE '2026-12-31', 'u', 0, 0, FALSE, FALSE)""")
    sql("""INSERT INTO recall_case_event (recall_number, step, assessment, note, user_name, recorded_at)
          VALUES ('K', 'close', NULL, 'x', 'zb', TIMESTAMP '2027-01-01 09:00:00')""")
    run(Nil, 2)
    list("open", 2) shouldBe empty
    list("all", 2).flatMap(_.events).flatMap(_.note).sorted shouldBe List(
      "Recorded a step on the recall case.",
      "Resolved automatically: FDA has closed the recall.",
      "Resolved: closed the recall case."
    )
  }

  it should "not alert a recall whose case was already closed" in {
    reset()
    sql("""INSERT INTO recall_case_event (recall_number, step, assessment, note, user_name, recorded_at)
          VALUES ('K', 'close', NULL, 'x', 'zb', TIMESTAMP '2026-12-30 09:00:00')""")
    run(List(recall("K")))
    list("all") shouldBe empty
  }

  it should "alert recent early announcements once, when the table exists" in {
    reset()
    sql("""CREATE TABLE early_notice (link VARCHAR PRIMARY KEY, title VARCHAR, company VARCHAR,
          product VARCHAR, published_at TIMESTAMP, summary VARCHAR, first_seen_at TIMESTAMP)""")
    sql("""INSERT INTO early_notice VALUES ('https://www.fda.gov/new', 't', 'Acme', 'Drug X',
          TIMESTAMP '2026-12-30 00:00:00', 's', TIMESTAMP '2026-12-30 00:00:00')""")
    sql("""INSERT INTO early_notice VALUES ('https://www.fda.gov/old', 't', 'Acme', 'Drug Y',
          TIMESTAMP '2026-10-01 00:00:00', 's', TIMESTAMP '2026-10-01 00:00:00')""")
    run(Nil)
    run(Nil, 1)
    list("all").map(a => (a.title, a.kind, a.link)) shouldBe
      List(("Drug X", "early_notice", Some("https://www.fda.gov/new")))
    sql("DROP TABLE early_notice")
  }

  it should "give an old affected recall its own alert on the first run, due from now" in {
    reset()
    run(List(recall("A", answer = Answer.Affected, daysAgo = 60), recall("C", daysAgo = 60)))
    val all = list()
    all.map(_.kind).sorted shouldBe List("backlog", "recall")
    val own = all.find(_.kind == "recall").get
    (own.recallNumber, own.dueAt.take(16)) shouldBe (Some("A"), "2027-01-01T12:00")
  }

  it should "alert a backlog recall that a purchase upload makes affected" in {
    reset()
    run(List(recall("B", daysAgo = 60), recall("C", daysAgo = 60)))
    list().map(_.kind) shouldBe List("backlog")
    val uploaded = List(recall("B", answer = Answer.Affected, daysAgo = 60), recall("C", daysAgo = 60))
    run(uploaded, 30)
    run(uploaded, 31)
    val own = list("open", 31).filter(_.kind == "recall")
    own.map(a => (a.recallNumber, a.answer, a.dueAt.take(16))) shouldBe
      List((Some("B"), Some("affected"), "2027-01-02T18:00"))
  }

  it should "raise nothing for no_match until it changes" in {
    reset()
    run(List(recall("N", answer = Answer.NoMatch), recall("O", answer = Answer.NoMatch, daysAgo = 60)))
    list("all") shouldBe empty
    run(List(recall("N"), recall("O", answer = Answer.Affected, daysAgo = 60)), 1)
    list().flatMap(_.recallNumber).sorted shouldBe List("N", "O")
  }

  it should "resolve an alert that turns to no_match, and raise again if it comes back" in {
    reset()
    run(List(recall("A", answer = Answer.Affected)))
    run(List(recall("A", answer = Answer.NoMatch)), 1)
    run(List(recall("A", answer = Answer.NoMatch)), 2)
    list("open", 2) shouldBe empty
    list("all", 2).head.events.flatMap(_.note) shouldBe
      List("Resolved automatically: No match found as of 2027-01-01 in your purchases and formulary.")
    (3 to 6).foreach { hour =>
      val answer = if hour % 2 == 1 then Answer.Affected else Answer.NoMatch
      run(List(recall("A", answer = answer)), hour)
      list("open", hour).size shouldBe hour % 2
    }
  }

  it should "leave an acknowledged alert open and note that it turned to no_match" in {
    reset()
    run(List(recall("A")))
    val ack = AlertStep("acknowledge", None, None, Some("zb")).asJson
    send(Method.POST, s"/api/alerts/${list().head.alertId}/steps", ack)._1 shouldBe Status.Created
    run(List(recall("A", answer = Answer.NoMatch)), 1)
    run(List(recall("A", answer = Answer.NoMatch)), 2)
    val a = list("open", 2).head
    (a.state, a.events.map(_.step)) shouldBe ("acknowledged", List("acknowledged", "note"))
  }

  it should "not alert an affected recall whose case was closed with nothing newer" in {
    reset()
    sql("""INSERT INTO recall_case_event (recall_number, step, assessment, note, user_name, recorded_at)
          VALUES ('K', 'close', NULL, 'x', 'zb', TIMESTAMP '2026-12-30 09:00:00')""")
    run(List(recall("K", answer = Answer.Affected)))
    list("all") shouldBe empty
  }
