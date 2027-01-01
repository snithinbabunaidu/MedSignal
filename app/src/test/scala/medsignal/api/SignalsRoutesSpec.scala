package medsignal.api

import org.http4s.Status

class SignalsRoutesSpec extends ApiSpecBase:

  private def signals(query: String): List[SignalRow] =
    val (status, json) = get(s"/api/signals$query")
    status shouldBe Status.Ok
    as[List[SignalRow]](json)

  behavior of "GET /api/signals"

  it should "order by score descending" in {
    signals("").flatMap(_.signal.score) shouldBe List(5.5, 4.5, 3.5, 2.5, 1.5)
  }

  it should "filter by class and give the drug's name" in {
    val rows = signals("?class=SGLT2%20inhibitor")
    rows should have length 3
    rows.map(_.drugName).toSet shouldBe Set("canagliflozin", "empagliflozin")
    rows.flatMap(_.drugClass).toSet shouldBe Set("SGLT2 inhibitor")
  }

  it should "filter by labeled=unlabeled" in {
    signals("?labeled=unlabeled") should have length 3
  }

  it should "return 2 rows for limit=2" in {
    signals("?limit=2") should have length 2
  }

  it should "answer 400 to a limit that is not a number" in {
    get("/api/signals?limit=many")._1 shouldBe Status.BadRequest
  }

  it should "show a triage event posted after the publish in the status" in {
    signals("?status=dismiss") shouldBe empty
    sql(
      "INSERT INTO triage_event (event_id, rxcui, term, decision, note, user_name, decided_at) VALUES ('e-1', '6809', 'PANCREATITIS', 'dismiss', NULL, 'zb', TIMESTAMP '2026-12-07 09:00:00')"
    )
    signals("?status=dismiss").map(r => (r.signal.rxcui, r.signal.term)) shouldBe List(
      ("6809", "PANCREATITIS")
    )
    signals("?status=open").map(_.signal.term) should not contain "PANCREATITIS"
  }

  it should "keep a tagged term out of the ranked list and still show it on request" in {
    sql("INSERT INTO term_category VALUES ('PANCREATITIS', 'efficacy')")
    val ranked = signals("")
    ranked.map(_.signal.term) should not contain "PANCREATITIS"
    ranked.flatMap(_.signal.category) shouldBe empty
    signals("?category=nonclinical").map(r => (r.signal.term, r.signal.category)).distinct shouldBe List(
      ("PANCREATITIS", Some("efficacy"))
    )
    signals("?category=efficacy") should have length signals("?category=nonclinical").length.toLong
    signals("?category=all") should have length 5
    signals("?category=device") shouldBe empty
  }

  it should "give the cases set aside beside each signal and in all" in {
    sql("INSERT INTO set_aside VALUES ('6809', 'PANCREATITIS', 7)")
    sql("INSERT INTO set_aside_total VALUES ('many_drugs', 49191)")
    val rows = signals("?category=all")
    rows.filter(_.signal.setAsideCases == 7L).map(r => (r.signal.rxcui, r.signal.term)) shouldBe List(
      ("6809", "PANCREATITIS")
    )
    rows.count(_.signal.setAsideCases == 0L) shouldBe 4
    val (status, json) = get("/api/signals/scope")
    status shouldBe Status.Ok
    as[CountScope](json) shouldBe CountScope(49191L)
  }

  it should "show a signal that looks like one source without ranking it" in {
    sql("INSERT INTO pair_flag VALUES ('6809', 'PANCREATITIS', 'TEVA', NULL)")
    signals("?category=all").map(r => (r.signal.rxcui, r.signal.term)) should not contain (
      ("6809", "PANCREATITIS")
    )
    signals("?category=all&clusters=flagged").map(_.signal.singleSender) shouldBe List(Some("TEVA"))
    signals("?category=all&clusters=all") should have length 5
  }

  it should "list the terms counted in a grouped signal" in {
    sql("INSERT INTO term_group VALUES ('PANCREATITIS', 'PANCREATITIS ACUTE')")
    signals("?category=all&clusters=all").flatMap(r =>
      r.signal.groupedTerms
    ) should contain only "PANCREATITIS ACUTE"
  }

  it should "list the queue by tier once signals are ranked, and everything on request" in {
    val one = signals("?category=clinical").head.signal
    sql(s"INSERT INTO signal_priority VALUES ('${one.rxcui}', '${one.term.replace("'", "''")}', 2, TRUE)")
    signals("").map(r => (r.signal.rxcui, r.signal.term, r.signal.tier)) shouldBe List(
      (one.rxcui, one.term, Some(2))
    )
    signals("?queue=all").length should be > 1
    // a dismissed signal has left the queue, so asking for dismissed signals lists them all
    val other = signals("?queue=all").map(_.signal).find(_.term != one.term).get
    sql(
      "INSERT INTO triage_event (event_id, rxcui, term, decision, user_name, decided_at) VALUES " +
        s"('q5', '${other.rxcui}', '${other.term.replace("'", "''")}', 'dismiss', 'nb', CURRENT_TIMESTAMP)"
    )
    signals("?status=dismiss").map(r => (r.signal.rxcui, r.signal.term)) should contain(
      (other.rxcui, other.term)
    )
    sql("DELETE FROM triage_event WHERE event_id = 'q5'")
    sql("DELETE FROM signal_priority")
  }
