package medsignal.api.reports

import java.time.{Instant, LocalDate, YearMonth, ZoneId}

import medsignal.api.impact.Answer
import medsignal.api.purchases.{SiteItem, SiteRecall}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FiguresSpec extends AnyFlatSpec with should.Matchers:

  private val utc = ZoneId.of("UTC")
  private val chicago = ZoneId.of("America/Chicago")

  private def at(text: String): Instant = Instant.parse(text + ":00Z")

  private def alert(id: String, recall: String, raised: String, due: Option[String] = None) =
    AlertRow(id, recall, Some(s"title $recall"), at(raised), due.map(at))

  private def ack(id: String, when: String, user: String = "zb") =
    AlertStep(id, "acknowledged", user, None, at(when))

  private def step(recall: String, name: String, when: String, assessment: Option[String] = None) =
    CaseRow(recall, name, assessment, None, "ab", at(when))

  private def december(now: String, zone: ZoneId = utc) =
    Period.of(YearMonth.of(2026, 12), zone, at(now)).get

  private def figures(log: Log, period: Period, zone: ZoneId = utc) =
    val h = Packets.recalls(log, Map.empty, period, zone)
    (h.summary, h.figures.map(f => f.label -> f.value).toMap, h.recalls, h.overdue)

  private def matching(number: String, answer: Answer = Answer.Affected, source: String = "purchase") =
    SiteRecall(
      number,
      "Class I",
      "Ongoing",
      None,
      None,
      None,
      LocalDate.parse("2026-11-01"),
      None,
      answer,
      "why",
      None,
      List(SiteItem(source, "x", None, None, None, None, answer, "why"))
    )

  private val backlog = Log(
    groups = List(Group("b", List("D-7", "D-8", "D-9"), at("2026-12-01T00:00"), Some(at("2026-12-02T00:00"))))
  )

  behavior of "a month"

  it should "run from midnight to midnight of the site's zone, across a year end" in {
    val p = Period.of(YearMonth.of(2026, 12), chicago, at("2027-02-01T00:00")).get
    (p.start, p.cutoff, p.partial) shouldBe ((at("2026-12-01T06:00"), at("2027-01-01T06:00"), false))
    p.holds(at("2027-01-01T05:59")) shouldBe true
    p.holds(at("2027-01-01T06:00")) shouldBe false
  }

  it should "be cut at now while it runs, and not exist before it starts" in {
    val p = december("2026-12-10T12:00")
    (p.cutoff, p.partial) shouldBe ((at("2026-12-10T12:00"), true))
    Period.of(YearMonth.of(2027, 1), utc, at("2026-12-31T23:59")) shouldBe None
    Period.of(YearMonth.of(2027, 1), ZoneId.of("Asia/Kolkata"), at("2026-12-31T20:00")) should not be empty
  }

  behavior of "the median"

  it should "take the middle value, or the mean of two" in {
    Packets.median(Nil) shouldBe None
    Packets.median(List(3.0)) shouldBe Some(3.0)
    Packets.median(List(9.0, 1.0, 2.0)) shouldBe Some(2.0)
    Packets.median(List(4.0, 1.0, 2.0, 100.0)) shouldBe Some(3.0)
  }

  behavior of "the packet figures"

  it should "say nothing was recorded for an empty month" in {
    val (summary, values, recalls, overdue) = figures(Log(), december("2027-01-05T00:00"))
    summary should include("records no recall activity")
    summary should include("does not show that no recall applied")
    (values("Handled"), values("Median time to acknowledge"), values("Median time to close")) shouldBe
      (("0", "Not recorded", "Not recorded"))
    (recalls, overdue) shouldBe ((Nil, Nil))
  }

  it should "count new, affected, closed and open, with medians in hours" in {
    val log = Log(
      alerts = List(
        alert("1", "D-1", "2026-12-01T08:00"),
        alert("2", "D-2", "2026-12-02T08:00"),
        alert("3", "D-3", "2026-11-20T08:00")
      ),
      alertSteps = List(ack("1", "2026-12-01T10:00"), ack("2", "2026-12-02T14:00")),
      cases = List(
        step("D-1", "assess", "2026-12-01T11:00", Some("affects_us")),
        step("D-1", "close", "2026-12-02T08:00"),
        step("D-2", "assess", "2026-12-03T00:00", Some("cannot_tell"))
      )
    )
    val (summary, values, recalls, _) = figures(log, december("2027-01-05T00:00"))
    values shouldBe Map(
      "Match purchases now" -> "0",
      "Assessed as affecting us" -> "1",
      "Handled" -> "2",
      "New" -> "2",
      "Closed" -> "1",
      "Still open" -> "2",
      "Median time to acknowledge" -> "4.0 h",
      "Median time to close" -> "24.0 h",
      "Overdue" -> "0"
    )
    summary shouldBe
      "December 2026: 2 recalls handled by a person, 2 new, 1 closed, 2 still open, 0 overdue."
    recalls.map(_.recallNumber) shouldBe List("D-1", "D-2") // D-3: open, nobody acted
  }

  it should "leave out a recall closed before the month with nothing since" in {
    val log = Log(cases =
      List(
        step("D-1", "assess", "2026-11-01T00:00", Some("not_us")),
        step("D-1", "close", "2026-11-02T00:00")
      )
    )
    figures(log, december("2027-01-05T00:00"))._2("Handled") shouldBe "0"
  }

  it should "count a reopened case as open, and as closed in the month before it was reopened" in {
    val log = Log(cases =
      List(
        step("D-1", "assess", "2026-12-01T00:00", Some("affects_us")),
        step("D-1", "close", "2026-12-02T00:00"),
        step("D-1", "assess", "2027-01-03T00:00", Some("affects_us"))
      )
    )
    val dec = figures(log, december("2027-01-05T00:00"))._2
    (dec("Closed"), dec("Still open")) shouldBe (("1", "0"))
    val jan = figures(log, Period.of(YearMonth.of(2027, 1), utc, at("2027-01-05T00:00")).get)._2
    (jan("Handled"), jan("New"), jan("Closed"), jan("Still open")) shouldBe (("1", "0", "0", "1"))
    CaseState(log).closing shouldBe None
  }

  it should "list what is past its due time, and not what is not yet due" in {
    val log = Log(
      alerts = List(
        alert("1", "D-1", "2026-12-01T00:00", Some("2026-12-02T00:00")),
        alert("2", "D-2", "2026-12-30T00:00", Some("2027-01-02T00:00"))
      ),
      pulls = List(
        PullRow("t1", "D-2", "ICU", "ab", at("2026-12-30T01:00"), Some(at("2026-12-30T05:00"))),
        PullRow("t2", "D-2", "ED", "ab", at("2026-12-30T01:00"), Some(at("2026-12-30T05:00")))
      ),
      pullSteps = List(PullStep("t2", "confirmed", Some(0), None, "cd", at("2026-12-30T02:00")))
    )
    val (_, values, _, overdue) = figures(log, december("2027-01-05T00:00"))
    values("Overdue") shouldBe "2"
    overdue.map(o => (o.recallNumber, o.what)) shouldBe
      List(("D-1", "Alert not acknowledged"), ("D-2", "Pull not confirmed: ICU"))
  }

  behavior of "what MedSignal did by itself"

  it should "not count as handled" in {
    val log = Log(
      alerts = List(alert("1", "D-1", "2026-12-01T00:00", Some("2026-12-02T00:00"))),
      alertSteps = List("escalated", "sent", "send_failed", "note", "resolved").map(s =>
        AlertStep("1", s, "MedSignal", None, at("2026-12-03T00:00"))
      )
    )
    val (summary, values, recalls, _) = figures(log, december("2027-01-05T00:00"))
    (values("Handled"), values("New"), values("Still open")) shouldBe (("0", "1", "1"))
    recalls shouldBe empty
    summary should include("0 recalls handled by a person")
  }

  it should "leave a grouped alert as one line, whatever it covers" in {
    val h = Packets.recalls(backlog, Map.empty, december("2027-01-05T00:00"), utc)
    h.grouped shouldBe List(
      "One alert groups 3 older recalls that could not be told from your records: not reviewed."
    )
    h.figures.filter(f => Set("Handled", "New", "Still open", "Overdue")(f.label)).map(_.value) shouldBe
      List("0", "0", "0", "0")
    (h.recalls, h.overdue) shouldBe ((Nil, Nil))
  }

  it should "say who reviewed the group, without counting its recalls" in {
    val log = backlog.copy(alertSteps = List(ack("b", "2026-12-03T09:00", "Dana")))
    val h = Packets.recalls(log, Map.empty, december("2027-01-05T00:00"), utc)
    h.grouped.head should endWith("reviewed by Dana on 2026-12-03 09:00.")
    h.recalls shouldBe empty
    val later = Period.of(YearMonth.of(2027, 1), utc, at("2027-01-05T00:00")).get
    Packets.recalls(log, Map.empty, later, utc).grouped shouldBe empty
  }

  it should "count a grouped recall once a person acts on it" in {
    val log = backlog.copy(cases = List(step("D-8", "assess", "2026-12-04T00:00", Some("not_us"))))
    val (_, values, recalls, _) = figures(log, december("2027-01-05T00:00"))
    (values("Handled"), values("Still open"), values("New")) shouldBe (("1", "1", "0"))
    recalls.map(_.recallNumber) shouldBe List("D-8")
  }

  behavior of "what matches and what was assessed"

  it should "put first the recalls that match purchases and that nobody assessed" in {
    val log = Log(cases = List(step("D-2", "assess", "2026-12-04T00:00", Some("affects_us"))))
    val sites = List(
      matching("D-1"),
      matching("D-2"),
      matching("D-3", Answer.CannotTell),
      matching("D-4", source = "formulary")
    )
    val h = Packets.recalls(log, Map.empty, december("2027-01-05T00:00"), utc, Some(sites))
    h.gap.map(_.recallNumber) shouldBe List("D-1")
    h.figures.take(3).map(f => f.label -> f.value) shouldBe List(
      "Match purchases, not assessed" -> "1",
      "Match purchases now" -> "2",
      "Assessed as affecting us" -> "1"
    )
    h.summary should startWith("1 recall matches your purchases and has not been assessed. ")
  }

  it should "not say none match when nothing could be matched" in {
    def shown(matched: Option[List[SiteRecall]], loaded: Boolean) =
      Packets
        .recalls(Log(), Map.empty, december("2027-01-05T00:00"), utc, matched, loaded)
        .figures
        .head
        .value
    (shown(None, true), shown(Some(Nil), false), shown(Some(Nil), true)) shouldBe
      (("Not recorded", "Not recorded", "0"))
  }

  behavior of "the recall record"

  private val stamp = Stamp("This site", "UTC", "2027-01-05 00:00", None)

  private def record(log: Log) =
    Records.build(stamp, RecallInfo("D-1"), false, log, None, false, at("2027-01-05T00:00"), utc)

  it should "show every missing step as not recorded" in {
    val r = record(Log())
    r.milestones.map(m => m.label -> m.value) shouldBe List(
      "First raised by MedSignal" -> None,
      "Acknowledged" -> None,
      "Assessment" -> None,
      "Unit pulls confirmed" -> None,
      "Case closed" -> None,
      "Time from alert to close" -> None
    )
    r.unitsNote.get should startWith("Not recorded")
    r.checksNote.get should startWith("Not recorded")
    r.purchasesNote should startWith("Not recorded")
    Records.missing(CaseState(Log())) should have size 6
  }

  it should "give who acknowledged, how long after, the pulls and the time to close" in {
    val r = record(
      Log(
        alerts = List(alert("1", "D-1", "2026-12-01T08:00")),
        alertSteps = List(ack("1", "2026-12-01T09:30", "Dana")),
        cases = List(
          step("D-1", "assess", "2026-12-01T10:00", Some("affects_us")),
          step("D-1", "close", "2026-12-04T08:00")
        ),
        pulls = List(PullRow("t1", "D-1", "ICU", "ab", at("2026-12-01T10:00"), Some(at("2026-12-01T11:00")))),
        pullSteps = List(
          PullStep("t1", "confirmed", Some(5), None, "cd", at("2026-12-01T12:00")),
          PullStep("t1", "confirmed", Some(4), Some("recount"), "cd", at("2026-12-01T13:00"))
        )
      )
    )
    val values = r.milestones.map(m => m.label -> m).toMap
    values("Acknowledged").value shouldBe Some("Dana, 2026-12-01 09:30")
    values("Acknowledged").detail shouldBe Some("1 h 30 min after the alert")
    values("Time from alert to close").value shouldBe Some("3 d 0 h")
    r.units.map(u => (u.unit, u.status, u.quantity, u.flag)) shouldBe
      List(("ICU", "Confirmed", Some(4), Some("Confirmed late")))
    r.quantityTotal shouldBe Some(4)
    r.timeline.count(_.step == "Pull confirmed") shouldBe 2
  }

  it should "not read a grouped alert or its review as work on the recall" in {
    val r = record(
      Log(
        groups = List(Group("b", List("D-1", "D-2"), at("2026-12-01T00:00"), None)),
        alertSteps = List(
          ack("b", "2026-12-02T00:00", "Dana"),
          AlertStep("b", "escalated", "MedSignal", None, at("2026-12-03T00:00"))
        )
      )
    )
    val values = r.milestones.map(m => m.label -> m).toMap
    values("Acknowledged").value shouldBe None
    values("First raised by MedSignal").detail.get should include("that is not a review of this recall")
    r.timeline.map(e => (e.step.startsWith("Grouped"), e.user)) shouldBe
      List((true, None), (true, Some("Dana")), (true, None))
    r.timeline.last.step should endWith("(automatic)")
  }

  it should "mark what MedSignal added by itself, and name no person for it" in {
    val r = record(
      Log(
        alerts = List(alert("1", "D-1", "2026-12-01T00:00")),
        alertSteps = List(AlertStep("1", "resolved", "MedSignal", None, at("2026-12-02T00:00"))),
        cases = List(
          CaseRow(
            "D-1",
            "pull",
            None,
            Some("ICU removed 3: the first unit to confirm stock removed."),
            "Lee",
            at("2026-12-03T00:00")
          )
        )
      )
    )
    r.timeline.map(_.user) shouldBe List(None, None, Some("Lee"))
    r.timeline(1).step shouldBe "Alert resolved (automatic)"
    r.timeline(2).step should include("added automatically")
    r.milestones.find(_.label == "Acknowledged").flatMap(_.value) shouldBe None
  }

  behavior of "the CSV"

  it should "not let a cell run as a formula" in {
    List("=1+1", "+1", "-1", "@x", "\tx", "  =x", "＝x").foreach(v => CsvOut.safe(v) shouldBe s"'$v")
    CsvOut.safe("ward 3 - shelf") shouldBe "ward 3 - shelf"
    CsvOut.cell("say \"=\",\nthen") shouldBe "\"say \"\"=\"\",\nthen\""
    CsvOut.cell("=HYPERLINK(\"x\")") shouldBe "\"'=HYPERLINK(\"\"x\"\")\""
  }

  behavior of "the shortages"

  private val formulary =
    List((Some("heparin"), None, None), (None, Some("00409123401"), None))

  it should "match by NDC or whole name, and drop resolved ones" in {
    val rows = List(
      ShortageRow(Some("Heparin Sodium Injection"), status = Some("Current")),
      ShortageRow(Some("Heparinoid Cream"), status = Some("Current")),
      ShortageRow(Some("Lidocaine"), ndc = Some("0409-1234-05"), status = Some("Current")),
      ShortageRow(Some("Heparin Lock"), status = Some("Resolved"))
    )
    Packets.shortages(Some(rows), formulary).items.map(_.name) shouldBe
      List("Heparin Sodium Injection", "Lidocaine")
  }

  it should "say why when nothing can be said" in {
    Packets.shortages(None, formulary).note should startWith("Not available")
    Packets.shortages(Some(Nil), formulary).note should startWith("Not available")
    Packets.shortages(Some(List(ShortageRow(Some("x")))), Nil).note should include("No formulary")
  }

  it should "read an NDC however it is written" in {
    Packets.productKey("0409-1234-05") shouldBe Some("004091234")
    Packets.productKey("00409123405") shouldBe Some("004091234")
    Packets.productKey("0409-1234") shouldBe Some("004091234")
    Packets.productKey("abc") shouldBe None
  }
