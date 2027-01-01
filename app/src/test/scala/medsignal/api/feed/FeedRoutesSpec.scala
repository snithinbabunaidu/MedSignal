package medsignal.api.feed

import java.time.{Clock, Instant, LocalDate, LocalDateTime, ZoneOffset}

import scala.concurrent.duration.*

import cats.effect.{Deferred, IO}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import doobie.Transactor
import doobie.implicits.*
import medsignal.api.ApiSpecBase
import medsignal.api.jobs.{Job, Jobs}
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.implicits.*

class FeedRoutesSpec extends ApiSpecBase:

  (Jobs.ensureTables *> FeedRoutes.ensureTables).transact(xa).unsafeRunSync()

  private val clock = Clock.fixed(Instant.parse("2027-01-01T12:00:00Z"), ZoneOffset.UTC)
  private val release = Deferred.unsafe[IO, Unit]

  private object Slow extends Job:
    val name = "recall-feed"
    val every = 1.hour
    def run(xa: Transactor[IO]): IO[String] = release.get.as("done")

  private val routes = FeedRoutes.routes(xa, clock, List(Slow)).orNotFound

  private def ask[A: io.circe.Decoder](method: Method, path: String): (Status, A) =
    val response = routes.run(Request[IO](method, Uri.unsafeFromString(path))).unsafeRunSync()
    val body = response.as[String].unsafeRunSync()
    (response.status, io.circe.parser.decode[A](body).fold(e => fail(s"$body: $e"), identity))

  private val now = LocalDateTime.of(2027, 1, 1, 12, 0)

  "GET /api/feed" should "say that nothing is loaded" in {
    val (status, state) = ask[FeedState](Method.GET, "/api/feed")
    status shouldBe Status.Ok
    (state.recalls, state.stale, state.lastSuccessAt) shouldBe (0L, true, None)
    state.message should startWith("No recalls are loaded")
  }

  it should "count recalls, open ones and recent early notices" in {
    sql("""INSERT INTO recall_notice VALUES ('D-1', NULL, 'Class I', 'Ongoing', 'r', 'p', 'c', 'f',
           DATE '2026-12-30', 'u', 0, 0, FALSE, FALSE)""")
    sql("""INSERT INTO recall_notice VALUES ('D-2', NULL, 'Class I', 'Terminated', 'r', 'p', 'c', 'f',
           DATE '2026-01-01', 'u', 0, 0, FALSE, FALSE)""")
    sql("""INSERT INTO early_notice VALUES ('https://www.fda.gov/a', 'A', NULL, NULL,
           TIMESTAMP '2026-12-31 00:00:00', NULL, TIMESTAMP '2026-12-31 01:00:00')""")
    sql("""INSERT INTO early_notice VALUES ('https://www.fda.gov/b', 'B', NULL, NULL,
           TIMESTAMP '2026-11-01 00:00:00', NULL, TIMESTAMP '2026-11-01 01:00:00')""")
    sql("""INSERT INTO job_run (name, ran_at, ok, message) VALUES ('recall-feed',
           TIMESTAMP '2027-01-01 08:00:00', TRUE, 'update')""")
    val state = ask[FeedState](Method.GET, "/api/feed")._2
    (state.recalls, state.open, state.earlyNotices, state.stale) shouldBe (2L, 1L, 1L, false)
    (state.latestReportDate, state.lastSuccessAt) shouldBe (Some("2026-12-30"), Some("2027-01-01T08:00:00Z"))
    state.message shouldBe "Updated 2027-01-01 08:00 UTC. Newest FDA report: 2026-12-30."
  }

  "the state" should "be stale only when our own check is over 24 hours old or never happened" in {
    def state(latest: LocalDate, success: LocalDateTime, failed: Option[String] = None) =
      FeedRoutes.state(1, 1, Some(latest), Some(success), failed, 0, now)
    val today = now.toLocalDate
    state(today.minusDays(14), now.minusHours(24)).stale shouldBe false
    state(today, now.minusHours(25), Some("openFDA: HTTP 500")).message shouldBe
      "The recall list may be out of date: it was last updated 2026-12-31 11:00 UTC. " +
      "Check the connection, then refresh. The last try failed: openFDA: HTTP 500."
    // an old FDA report is not our failure: it is said in words, not as out of date
    val quiet = state(today.minusDays(15), now)
    (quiet.stale, quiet.sourceQuiet) shouldBe (false, true)
    quiet.message shouldBe
      s"Checked 2027-01-01 12:00 UTC. The FDA's newest report is from ${today.minusDays(15)}."
    state(today.minusDays(14), now).sourceQuiet shouldBe false
    val old = state(today.minusDays(15), now.minusHours(25))
    (old.stale, old.sourceQuiet) shouldBe (true, false)
    FeedRoutes.state(5, 1, Some(today), None, None, 0, now).stale shouldBe true
  }

  "GET /api/early-notices" should "give the notices of the last days, newest first" in {
    ask[List[EarlyNotice]](Method.GET, "/api/early-notices")._2.map(_.title) shouldBe List("A")
    ask[List[EarlyNotice]](Method.GET, "/api/early-notices?days=90")._2.map(_.title) shouldBe List("A", "B")
  }

  "POST /api/feed/refresh" should "start one run and refuse a second while it runs" in {
    val first = ask[Refresh](Method.POST, "/api/feed/refresh")
    val second = ask[Refresh](Method.POST, "/api/feed/refresh")
    (first._1, first._2.started) shouldBe (Status.Accepted, true)
    (second._1, second._2.started) shouldBe (Status.Accepted, false)
    release.complete(()).unsafeRunSync()
    def runs = sql"SELECT COUNT(*) FROM job_run WHERE message = 'done'".query[Long].unique.transact(xa)
    (IO.sleep(20.millis) *> runs).iterateUntil(_ == 1).timeout(5.seconds).unsafeRunSync() shouldBe 1L
  }
