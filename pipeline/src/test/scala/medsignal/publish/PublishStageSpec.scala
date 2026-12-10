package medsignal.publish

import java.sql.{Date, ResultSet}
import java.util.concurrent.atomic.AtomicReference

import scala.util.Using

import com.typesafe.config.ConfigFactory
import medsignal.common.{Cadence, StageResult}
import medsignal.run.StageRegistry
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PublishStageSpec extends AnyFlatSpec with should.Matchers with PublishFixture {

  import PublishFixture._

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    writeResults()
  }

  /** A database in memory that lives until the test JVM ends; each test has its own. */
  private def database(name: String): ServingDb =
    ServingDb(s"jdbc:h2:mem:$name;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "")

  /** The nine publishers of this task; later tasks register publishers of their own. */
  private def shipped: Either[String, Seq[Publisher]] =
    PublisherRegistry.load().map(_.filter(p => Expected.contains(p.table)))

  private def stage(db: ServingDb, beforeCommit: () => Unit = () => ()): PublishStage =
    new PublishStage(() => shipped, () => db, beforeCommit)

  private def counts(db: ServingDb): Map[String, Long] =
    Using.resource(db.connect())(c => Expected.keys.map(t => t -> ServingDb.count(c, t)).toMap)

  private def stagingTables(db: ServingDb): Set[String] =
    Using.resource(db.connect())(c => ServingDb.tables(c).filter(_.startsWith("stg_")))

  private def query[A](db: ServingDb, sql: String)(read: ResultSet => A): Seq[A] =
    Using.resource(db.connect()) { c =>
      Using.resource(c.createStatement()) { s =>
        Using.resource(s.executeQuery(sql))(rows =>
          Iterator.continually(rows).takeWhile(_.next()).map(read).toList
        )
      }
    }

  behavior of "PublishStage"

  it should "copy every table with matching counts" in {
    val db = database("a1_copy")

    stage(db).run(testContext()) shouldBe StageResult(rowsIn = 25L, rowsOut = 25L, rowsRejected = 0L)

    counts(db) shouldBe Expected
    // values survive the trip: a joined list, empty optional columns, a date, the quoted column
    query(
      db,
      "SELECT term, sections_searched, deciding_set_id, deciding_version, passage FROM signal ORDER BY term"
    )(r =>
      (
        r.getString(1),
        r.getString(2),
        Option(r.getString(3)),
        Option(r.getObject(4)).map(_.toString),
        Option(r.getString(5))
      )
    ) shouldBe Seq(
      ("HAEMORRHAGE", "", None, None, None),
      ("LACTIC ACIDOSIS", "34084-4,43685-7", Some("s1"), Some("2"), Some(Passage)),
      ("NAUSEA", "", None, None, None),
      ("RASH", "", None, None, None)
    )
    query(
      db,
      "SELECT recall_number, rxcui, report_date, termination_date FROM recall ORDER BY recall_number"
    )(r => (r.getString(1), Option(r.getString(2)), r.getDate(3), Option(r.getDate(4)))) shouldBe Seq(
      ("D-001-2026", Some("1"), Date.valueOf("2026-11-30"), None),
      ("D-002-2026", Some("2"), Date.valueOf("2026-11-30"), Some(Date.valueOf("2026-11-30"))),
      ("D-004-2026", None, Date.valueOf("2026-11-30"), None)
    )
    query(db, """SELECT "check", observed FROM check_result ORDER BY "check"""")(r =>
      (r.getString(1), Option(r.getObject(2)).map(_.toString))
    ) shouldBe Seq(("freshness", None), ("keys", Some("0.0")))
    query(db, "SELECT rxcui, set_id, version FROM labeled_reaction")(r =>
      (r.getString(1), r.getString(2), r.getInt(3))
    ) shouldBe Seq(("1", "s1", 2))
  }

  it should "be idempotent and leave no staging table" in {
    val db = database("a1_twice")

    stage(db).run(testContext())
    stage(db).run(testContext()) shouldBe StageResult(25L, 25L, 0L)

    counts(db) shouldBe Expected
    stagingTables(db) shouldBe empty
  }

  it should "keep old rows readable until commit" in {
    val db = database("a1_reader")
    stage(db).run(testContext())
    val seenBeforeCommit = new AtomicReference(Option.empty[Long])
    // a reader on its own connection, while the publishing connection has replaced every row but not committed
    val reader = () => seenBeforeCommit.set(Some(Using.resource(db.connect())(ServingDb.count(_, "signal"))))

    try {
      writeSignals(Signals.take(3))
      stage(db, reader).run(testContext())
    } finally writeSignals(Signals)

    seenBeforeCommit.get() shouldBe Some(4L)
    counts(db)("signal") shouldBe 3L
    counts(db)("adverse_event_stat") shouldBe 6L
  }

  it should "roll back every table when one fails" in {
    val db = database("a1_rollback")
    stage(db).run(testContext())
    // signal is the last table copied, so the tables before it have already been replaced when it fails
    val broken = shipped.map(_.map(p => if (p.table == "signal") new TwiceSignalPublisher else p))
    val failing = new PublishStage(() => broken, () => db, () => ())

    try {
      writeSignals(Signals.take(3))
      a[java.sql.SQLException] should be thrownBy failing.run(testContext())
    } finally writeSignals(Signals)

    counts(db) shouldBe Expected
    stagingTables(db) shouldBe empty
    // the record of what was published rolled back with the rows: nothing needs replacing now
    shipped
      .map(PublishStage.publish(testContext(), db, _, () => ()))
      .getOrElse(Nil)
      .count(_.replaced) shouldBe 0
  }

  it should "leave a table alone when its rows did not change" in {
    val db = database("a1_unchanged")
    def replaced(): Seq[String] =
      shipped
        .map(PublishStage.publish(testContext(), db, _, () => ()))
        .getOrElse(Nil)
        .filter(_.replaced)
        .map(_.table)

    replaced() shouldBe Expected.keys.toSeq.sorted
    replaced() shouldBe empty
    try {
      writeSignals(Signals.take(3))
      // the signals changed, and with them the counts that are published for signal pairs
      replaced() shouldBe Seq("adverse_event_stat", "signal")
    } finally writeSignals(Signals)
    replaced() shouldBe Seq("adverse_event_stat", "signal")
    counts(db) shouldBe Expected
  }

  it should "fill a table again when its row count no longer matches the record" in {
    val db = database("a1_edited")
    stage(db).run(testContext())
    Using.resource(db.connect())(ServingDb.execute(_, "DELETE FROM drug WHERE rxcui = '2'")) shouldBe 1

    val again = shipped.map(PublishStage.publish(testContext(), db, _, () => ())).getOrElse(Nil)

    again.filter(_.replaced).map(_.table) shouldBe Seq("drug")
    counts(db) shouldBe Expected
  }

  it should "fill every table again when skipUnchanged is off" in {
    val db = database("a1_always")
    stage(db).run(testContext())
    System.setProperty("medsignal.publish.skipUnchanged", "false")
    ConfigFactory.invalidateCaches()
    try
      shipped
        .map(PublishStage.publish(testContext(), db, _, () => ()))
        .getOrElse(Nil)
        .count(_.replaced) shouldBe 9
    finally {
      System.clearProperty("medsignal.publish.skipUnchanged")
      ConfigFactory.invalidateCaches()
    }
  }

  it should "store the rows of a table in the order its publisher names" in {
    val db = database("a1_order")
    stage(db).run(testContext())

    // the fixture lists NAUSEA before LACTIC ACIDOSIS; _ROWID_ is the order H2 stored the rows in
    query(db, "SELECT rxcui, term FROM signal ORDER BY _ROWID_")(r =>
      (r.getString(1), r.getString(2))
    ) shouldBe
      Seq(("1", "LACTIC ACIDOSIS"), ("1", "NAUSEA"), ("2", "HAEMORRHAGE"), ("2", "RASH"))
  }

  behavior of "PublishStage.fingerprint"

  it should "not depend on the order of the rows" in {
    import spark.implicits._
    val rows = Seq(("a", Option(1)), ("b", None), ("c", Option(3)))
    PublishStage.fingerprint(rows.toDF("k", "v")) shouldBe PublishStage.fingerprint(
      rows.reverse.toDF("k", "v")
    )
    PublishStage.fingerprint(rows.toDF("k", "v")).rows shouldBe 3L
  }

  it should "change when one value changes, and when a value moves to the next column" in {
    import spark.implicits._
    val before = Seq(("a", Option("x"), Option.empty[String]), ("b", None, None)).toDF("k", "v", "w")
    val edited = Seq(("a", Option("y"), Option.empty[String]), ("b", None, None)).toDF("k", "v", "w")
    val moved = Seq(("a", Option.empty[String], Option("x")), ("b", None, None)).toDF("k", "v", "w")
    PublishStage.fingerprint(edited) should not be PublishStage.fingerprint(before)
    PublishStage.fingerprint(moved) should not be PublishStage.fingerprint(before)
  }

  it should "be zero for no rows" in {
    import spark.implicits._
    PublishStage.fingerprint(Seq.empty[(String, Int)].toDF("k", "v")) shouldBe Fingerprint(0L, "0")
  }

  behavior of "PublishStage"

  it should "never touch triage_event" in {
    val db = database("a1_triage")
    Using.resource(db.connect()) { c =>
      ServingDb.execute(
        c,
        "CREATE TABLE triage_event (event_id VARCHAR PRIMARY KEY, decision VARCHAR NOT NULL)"
      )
      ServingDb.execute(c, "INSERT INTO triage_event VALUES ('e1', 'dismissed')")
    }

    stage(db).run(testContext())
    stage(db).run(testContext())

    query(db, "SELECT event_id, decision FROM triage_event")(r => (r.getString(1), r.getString(2))) shouldBe
      Seq(("e1", "dismissed"))
  }

  it should "fail before the database is changed when no publisher is found or the registry reports a problem" in {
    val db = database("a1_none")
    val none = new PublishStage(() => Right(Seq.empty), () => db, () => ())
    val problem = new PublishStage(() => Left("x.conf: missing key 'class'"), () => db, () => ())

    the[IllegalStateException] thrownBy none.run(testContext()) should have message
      "publish.serving: no publisher is registered"
    the[IllegalStateException] thrownBy problem.run(testContext()) should have message
      "publish.serving: x.conf: missing key 'class'"
    Using.resource(db.connect())(ServingDb.tables(_)) should not contain "signal"
  }

  it should "be registered for every cadence, after the quality checks" in {
    val registered = StageRegistry.load().map(_.find(_.stage.name == "publish.serving"))
    registered.map(_.map(_.stage.getClass.getSimpleName)) shouldBe Right(Some("PublishStage"))
    registered.map(_.map(_.stage.cadences)) shouldBe Right(Some(Cadence.all.toSet))
    registered.map(_.exists(_.after.contains("quality.checks"))) shouldBe Right(true)
    registered.map(_.exists(_.always)) shouldBe Right(false)
  }
}
