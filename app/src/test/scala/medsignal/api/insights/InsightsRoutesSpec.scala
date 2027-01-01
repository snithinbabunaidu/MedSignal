package medsignal.api.insights

import java.nio.charset.StandardCharsets
import java.util.UUID

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import medsignal.api.{ApiError, ApiSpecBase, AppConfig, Database, Respond, Routes, SignalRow}
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.implicits.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class InsightsRoutesSpec extends ApiSpecBase:

  private def read[A: io.circe.Decoder](path: String): A =
    val (status, json) = get(path)
    status shouldBe Status.Ok
    as[A](json)

  behavior of "GET /api/insights/overview"

  it should "count the seeded drugs, classes, signals, reactions and flags" in {
    val overview = read[Overview]("/api/insights/overview")
    overview.drugs shouldBe 3
    overview.drugClasses shouldBe 2
    overview.drugsWithSignals shouldBe 3
    overview.signals shouldBe 5
    overview.reactions shouldBe 4
    overview.spikeFlagged shouldBe 1
    overview.indicationFlagged shouldBe 0
  }

  it should "break the signals down by labeled status, the largest group first" in {
    read[Overview]("/api/insights/overview").labeled shouldBe List(
      StatusCount("unlabeled", 3),
      StatusCount("labeled", 1),
      StatusCount("negated_only", 1)
    )
  }

  it should "count open recalls of formulary drugs by classification" in {
    val overview = read[Overview]("/api/insights/overview")
    overview.recallsPublished shouldBe Some(4)
    overview.openRecalls shouldBe List(RecallClassCount("Class I", 1), RecallClassCount("Class II", 1))
  }

  it should "leave out the coverage of tables that are not published" in {
    val overview = read[Overview]("/api/insights/overview")
    overview.exposure shouldBe None
    overview.trials shouldBe None
    overview.publishedAt shouldBe None
  }

  behavior of "GET /api/insights/classes"

  it should "list every class with its drugs and signals, the most signals first" in {
    read[List[ClassInsight]]("/api/insights/classes") shouldBe List(
      ClassInsight(
        Some("SGLT2 inhibitor"),
        drugs = 2,
        signals = 3,
        unlabeled = 3,
        open = 3,
        spikeFlagged = 1
      ),
      ClassInsight(Some("Hospital common"), drugs = 1, signals = 2, unlabeled = 0, open = 2, spikeFlagged = 0)
    )
  }

  behavior of "GET /api/insights/drugs"

  it should "rank the drugs by their number of signals, then by name" in {
    read[List[DrugInsight]]("/api/insights/drugs") shouldBe List(
      DrugInsight("1373458", "canagliflozin", Some("SGLT2 inhibitor"), 2, 2, Some(4.5)),
      DrugInsight("6809", "metformin", Some("Hospital common"), 2, 0, Some(5.5)),
      DrugInsight("1488564", "empagliflozin", Some("SGLT2 inhibitor"), 1, 1, Some(2.5))
    )
  }

  it should "return 1 drug for limit=1 and answer 400 to a limit that is not a number" in {
    read[List[DrugInsight]]("/api/insights/drugs?limit=1").map(_.name) shouldBe List("canagliflozin")
    get("/api/insights/drugs?limit=many")._1 shouldBe Status.BadRequest
    get("/api/insights/drugs?limit=0")._1 shouldBe Status.BadRequest
  }

  behavior of "GET /api/insights/reactions"

  it should "put the reaction that is a signal for the most drugs first" in {
    val reactions = read[List[ReactionInsight]]("/api/insights/reactions")
    reactions.head shouldBe ReactionInsight("KETOACIDOSIS", drugs = 2, cases = 75)
    reactions.map(_.term) should contain theSameElementsAs List(
      "KETOACIDOSIS",
      "LACTIC ACIDOSIS",
      "FOURNIER'S GANGRENE",
      "PANCREATITIS"
    )
  }

  behavior of "GET /api/insights/first-flagged"

  it should "count the signals by the quarter they were first flagged in, oldest first" in {
    read[List[QuarterSignals]]("/api/insights/first-flagged") shouldBe List(
      QuarterSignals("2015Q1", 1),
      QuarterSignals("2015Q2", 1),
      QuarterSignals("2016Q1", 1),
      QuarterSignals("2016Q3", 1),
      QuarterSignals("2018Q4", 1)
    )
  }

  behavior of "GET /api/insights/quarters"

  it should "add up cases, serious cases and deaths by quarter, oldest first" in {
    read[List[QuarterCases]]("/api/insights/quarters") shouldBe List(
      QuarterCases("2024Q1", cases = 10, seriousCases = 9, deathCases = 2),
      QuarterCases("2024Q2", cases = 10, seriousCases = 8, deathCases = 1)
    )
  }

  behavior of "GET /api/insights/growing"

  it should "rank by growth over four quarters among signals with enough cases" in {
    val rows = read[List[SignalRow]]("/api/insights/growing?minCases=20&limit=2")
    rows.map(r => (r.drugName, r.signal.term, r.signal.growth4q)) shouldBe List(
      ("canagliflozin", "FOURNIER'S GANGRENE", Some(0.5)),
      ("canagliflozin", "KETOACIDOSIS", Some(0.2))
    )
  }

  it should "use 50 cases as the default minimum" in {
    read[List[SignalRow]]("/api/insights/growing").map(_.signal.term) shouldBe List("KETOACIDOSIS")
  }

  it should "answer 400 to a minCases that is not a number" in {
    get("/api/insights/growing?minCases=few")._1 shouldBe Status.BadRequest
  }

  it should "show a triage decision made after the publish" in {
    sql(
      """INSERT INTO triage_event (event_id, rxcui, term, decision, note, user_name, decided_at) VALUES ('e-1', '1373458', 'KETOACIDOSIS', 'review', NULL, 'tester',
        TIMESTAMP '2026-12-08 09:00:00')"""
    )
    read[List[SignalRow]]("/api/insights/growing").map(_.signal.triageStatus) shouldBe List("review")
    read[Overview]("/api/insights/overview").triage shouldBe List(
      StatusCount("open", 4),
      StatusCount("review", 1)
    )
    read[List[ClassInsight]]("/api/insights/classes").map(c => (c.drugClass, c.open)) shouldBe List(
      (Some("SGLT2 inhibitor"), 2),
      (Some("Hospital common"), 2)
    )
  }

  behavior of "GET /api/insights/seriousness"

  it should "return ten bands that hold every signal, a share of 1 in the last band" in {
    val bands = read[List[SeriousBand]]("/api/insights/seriousness")
    bands.map(_.fromPercent) shouldBe List(0, 10, 20, 30, 40, 50, 60, 70, 80, 90)
    bands.map(_.signals).sum shouldBe 5
    bands.last shouldBe SeriousBand(90, 100, 4)
  }

  behavior of "InsightsQueries.bands"

  it should "fill the empty bands with 0 and keep a tenth of 10 in the last band" in {
    val bands = InsightsQueries.bands(List((10, 2L), (9, 1L), (0, 4L)))
    bands should have length 10
    bands.head shouldBe SeriousBand(0, 10, 4)
    bands.last shouldBe SeriousBand(90, 100, 3)
    bands.slice(1, 9).map(_.signals).toSet shouldBe Set(0L)
  }

/** With the optional tables published: exposure rates, trial evidence and the publish state. */
class InsightsOptionalTablesSpec extends ApiSpecBase:

  private def script(name: String): String =
    new String(getClass.getResourceAsStream(name).readAllBytes(), StandardCharsets.UTF_8)

  runScript(script("/V8/exposure.sql"))
  runScript(script("/V7/schema.sql"))
  sql("INSERT INTO trial_evidence VALUES ('6809', 'LACTIC ACIDOSIS', 3, 12, 900, 2, 'NCT00000001')")
  sql("INSERT INTO trial_evidence VALUES ('6809', 'NAUSEA', 5, 80, 900, 0, 'NCT00000002')")
  sql(
    """CREATE TABLE publish_state (table_name VARCHAR PRIMARY KEY, row_count BIGINT NOT NULL,
      fingerprint VARCHAR NOT NULL, published_at TIMESTAMP NOT NULL)"""
  )
  sql("INSERT INTO publish_state VALUES ('signal', 5, 'abc', TIMESTAMP '2026-12-07 12:23:13')")

  behavior of "GET /api/insights/overview with the optional tables"

  it should "report how many signals have a reporting rate and for which years" in {
    as[Overview](get("/api/insights/overview")._2).exposure shouldBe Some(
      ExposureCoverage(signals = 4, withRate = 3, firstYear = Some(2023), lastYear = Some(2024))
    )
  }

  it should "report the trial evidence pairs, their drugs and the signals they match" in {
    as[Overview](get("/api/insights/overview")._2).trials shouldBe Some(
      TrialCoverage(pairs = 2, drugs = 1, signalsWithEvidence = 1)
    )
  }

  it should "give the time of the last publish" in {
    as[Overview](get("/api/insights/overview")._2).publishedAt shouldBe Some("2026-12-07T12:23:13")
  }

class InsightsUnpublishedSpec extends AnyFlatSpec with should.Matchers:

  private val xa = Database.transactor(
    AppConfig(
      s"jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "sa",
      "",
      0
    )
  )

  behavior of "the insights endpoints before the first publish"

  it should "answer 503 with an ApiError" in {
    val response = Routes
      .api(xa)
      .orNotFound
      .run(Request[IO](Method.GET, Uri.unsafeFromString("/api/insights/overview")))
      .unsafeRunSync()
    response.status shouldBe Status.ServiceUnavailable
    io.circe.parser.parse(response.as[String].unsafeRunSync()).flatMap(_.as[ApiError]) shouldBe Right(
      ApiError(Respond.NotPublished)
    )
  }
