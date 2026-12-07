package medsignal.api

import java.time.LocalDate

import org.http4s.Status

class ChangesRoutesSpec extends ApiSpecBase:

  behavior of "GET /api/changes"

  it should "return events on or after since, newest first" in {
    val (status, json) = get("/api/changes?since=2026-12-06")
    status shouldBe Status.Ok
    val events = as[List[ChangeEvent]](json)
    events.map(_.runDate) shouldBe List(
      LocalDate.of(2026, 12, 7),
      LocalDate.of(2026, 12, 7),
      LocalDate.of(2026, 12, 6)
    )
    as[List[ChangeEvent]](get("/api/changes?since=2026-12-07")._2) should have length 2
  }

  it should "return the latest run date only without since" in {
    val events = as[List[ChangeEvent]](get("/api/changes")._2)
    events.map(_.runDate).distinct shouldBe List(LocalDate.of(2026, 12, 7))
    events should have length 2
  }

  it should "answer 400 to a bad date" in {
    val (status, json) = get("/api/changes?since=yesterday")
    status shouldBe Status.BadRequest
    as[ApiError](json).error should include("yyyy-MM-dd")
  }
