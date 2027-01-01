package medsignal.api

import org.http4s.Status

class HealthRoutesSpec extends ApiSpecBase:

  behavior of "GET /api/health"

  it should "return the latest metric row per stage" in {
    val (status, json) = get("/api/health")
    status shouldBe Status.Ok
    val health = as[Health](json)
    health.metrics.map(m => (m.stage, m.runId)) shouldBe List(("signals.signal", Some("run-2")))
    health.extractionScores.map(_.precision) shouldBe List(Some(0.85))
  }

  it should "give an empty checks list when the table is absent (runs before the table exists)" in {
    as[Health](get("/api/health")._2).checks shouldBe empty
  }

  it should "return C5's check results of the newest run, failures first" in {
    sql(
      """CREATE TABLE check_result (run_id VARCHAR, "check" VARCHAR, target VARCHAR, status VARCHAR,
        observed DOUBLE PRECISION, threshold DOUBLE PRECISION, message VARCHAR, checked_at TIMESTAMP)"""
    )
    sql(
      "INSERT INTO check_result VALUES ('run-1', 'keys', 'clean.case', 'fail', 9, 0, 'old run', TIMESTAMP '2026-12-06 06:00:00')"
    )
    sql(
      "INSERT INTO check_result VALUES ('run-2', 'row_count', 'clean.case', 'pass', 10, 1, 'ok', TIMESTAMP '2026-12-07 06:00:00')"
    )
    sql(
      "INSERT INTO check_result VALUES ('run-2', 'keys', 'clean.case', 'fail', 3, 0, '3 duplicated keys', TIMESTAMP '2026-12-07 06:00:00')"
    )
    val checks = as[Health](get("/api/health")._2).checks
    checks.map(c => (c.check, c.status)) shouldBe List(("keys", "fail"), ("row_count", "pass"))
    checks.head.observed shouldBe Some(3.0)
  }

  it should "put a warning after the failures and before the passes" in {
    sql(
      "INSERT INTO check_result VALUES ('run-2', 'ai_reader', 'ai_label_read', 'warn', 1, 0, 'unread', TIMESTAMP '2026-12-07 06:00:00')"
    )
    as[Health](get("/api/health")._2).checks.map(_.status) shouldBe List("fail", "warn", "pass")
  }
