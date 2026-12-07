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
      "INSERT INTO triage_event VALUES ('e-1', '6809', 'PANCREATITIS', 'dismiss', NULL, 'zb', TIMESTAMP '2026-12-07 09:00:00')"
    )
    signals("?status=dismiss").map(r => (r.signal.rxcui, r.signal.term)) shouldBe List(
      ("6809", "PANCREATITIS")
    )
    signals("?status=open").map(_.signal.term) should not contain "PANCREATITIS"
  }
