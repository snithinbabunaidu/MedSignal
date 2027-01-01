package medsignal.triage

import medsignal.common.{Cadence, Delta, StageResult, StageRunner}
import medsignal.publish.ServingDb
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TriageMergeStageSpec extends AnyFlatSpec with Matchers with TriageFixture with BeforeAndAfterEach {

  override protected def beforeEach(): Unit = {
    super.beforeEach()
    dropTables()
  }

  private def stage(db: ServingDb): TriageMergeStage = new TriageMergeStage(() => db)

  behavior of "TriageMergeStage"

  it should "import valid events and reject the bad one" in {
    val db = databaseWithEvents("a4_merge_import")
    val ctx = testContext()

    stage(db).run(ctx) shouldBe StageResult(rowsIn = 4L, rowsOut = 3L, rowsRejected = 1L)

    storedDecisions.map(d => (d.eventId, d.rxcui, d.term, d.decision, d.note, d.user)) shouldBe Seq(
      ("e1", "1", "X", "review", Some("look at the label"), "nb"),
      ("e2", "1", "X", "dismiss", Some("known effect"), "nb"),
      ("e3", "2", "Y", "escalate", None, "zb")
    )
    storedDecisions.map(_.decidedAt.toString) shouldBe
      Seq("2026-12-08 09:00:00.0", "2026-12-08 10:00:00.0", "2026-12-08 09:30:00.0")
    val rejects = storedRejects
    rejects.map(r => (r.source, r.file, r.line, r.runId)) shouldBe
      Seq(("triage_event", "triage_event", 0L, ctx.runId))
    rejects.head.raw should startWith("e4|2|Y|maybe|")
    rejects.head.reason should startWith("unknown decision 'maybe'")
  }

  it should "be idempotent" in {
    val db = databaseWithEvents("a4_merge_twice")
    stage(db).run(testContext())
    val version = tableVersion(TriageMergeStage.Path)

    stage(db).run(testContext()) shouldBe StageResult(rowsIn = 4L, rowsOut = 0L, rowsRejected = 0L)

    storedDecisions.map(_.eventId) shouldBe Seq("e1", "e2", "e3")
    // nothing new: the table is not written, and the bad event is not rejected a second time
    tableVersion(TriageMergeStage.Path) shouldBe version
    storedRejects should have length 1
  }

  it should "yield zero rows and no failure when the triage_event table is missing" in {
    val db = database("a4_merge_no_table")

    stage(db).run(testContext()) shouldBe StageResult(0L, 0L, 0L)

    Delta.exists(TriageMergeStage.Path) shouldBe false
    storedRejects shouldBe empty
  }

  it should "import only the event added since the last run" in {
    val db = databaseWithEvents("a4_merge_later")
    stage(db).run(testContext())
    execute(
      db,
      "INSERT INTO triage_event VALUES ('e5', '3', ' z ', 'review', NULL, 'nb', TIMESTAMP '2026-12-09 08:00:00')"
    )

    stage(db).run(testContext()) shouldBe StageResult(rowsIn = 5L, rowsOut = 1L, rowsRejected = 0L)

    storedDecisions.map(d => (d.eventId, d.term)) shouldBe
      Seq(("e1", "X"), ("e2", "X"), ("e3", "Y"), ("e5", "Z"))
  }

  it should "store the cases of a decision, also for a table that was stored without them" in {
    val db = databaseWithEvents("a4_merge_cases")
    stage(db).run(testContext())
    spark.read
      .format("delta")
      .load(TriageMergeStage.Path)
      .drop("cases")
      .write
      .format("delta")
      .mode("overwrite")
      .option("overwriteSchema", "true")
      .save(TriageMergeStage.Path)
    execute(
      db,
      "ALTER TABLE triage_event ADD COLUMN cases BIGINT",
      "UPDATE triage_event SET cases = 12 WHERE event_id = 'e2'"
    )

    stage(db).run(testContext()).rowsOut shouldBe 1L

    storedDecisions.map(d => (d.eventId, d.cases)) shouldBe Seq(("e1", None), ("e2", Some(12L)), ("e3", None))
  }

  it should "fail with a message naming the database when it cannot be reached" in {
    // IFEXISTS makes H2 refuse to create the file, so the connection fails
    val db = ServingDb(s"jdbc:h2:file:${dataDir.resolve("absent/serving")};IFEXISTS=TRUE", "sa", "")

    val failure = intercept[IllegalStateException](stage(db).run(testContext()))

    failure.getMessage should startWith("cannot reach the serving database at jdbc:h2:file:")
    Delta.exists(TriageMergeStage.Path) shouldBe false
  }

  it should "be registered, like triage.status, on every cadence" in {
    val merge = StageRunner.load("triage.merge")
    val status = StageRunner.load("triage.status")

    merge.map(_.name) shouldBe Right("triage.merge")
    status.map(_.name) shouldBe Right("triage.status")
    merge.map(_.cadences) shouldBe Right(Cadence.all.toSet)
    status.map(_.cadences) shouldBe Right(Cadence.all.toSet)
  }
}
