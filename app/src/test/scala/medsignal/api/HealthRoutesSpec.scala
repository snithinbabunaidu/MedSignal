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

  it should "give an empty checks list when the table is absent" in {
    as[Health](get("/api/health")._2).checks shouldBe empty
  }
