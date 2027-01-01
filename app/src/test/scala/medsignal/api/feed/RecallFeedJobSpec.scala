package medsignal.api.feed

import java.time.{Clock, Instant, LocalDate, ZoneOffset}
import java.util.UUID

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import doobie.*
import doobie.implicits.*
import medsignal.api.{AppConfig, Database}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class RecallFeedJobSpec extends AnyFlatSpec with Matchers:

  import FakeWeb.{record, Api}

  private val clock = Clock.fixed(Instant.parse("2027-01-01T00:00:00Z"), ZoneOffset.UTC)

  private def database(): Transactor[IO] =
    Database.transactor(
      AppConfig(
        s"jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "sa",
        "",
        0
      )
    )

  private def feed(answer: String => IO[Reply], key: Option[String] = None) =
    new RecallFeed(new OpenFda(FakeWeb.web(answer), key), clock)

  private def status(xa: Transactor[IO], number: String): (String, String, Option[String]) =
    sql"SELECT status, classification, rxcui FROM recall_notice WHERE recall_number = $number"
      .query[(String, String, Option[String])]
      .unique
      .transact(xa)
      .unsafeRunSync()

  private def count(xa: Transactor[IO], table: String): Long =
    Fragment.const(s"SELECT COUNT(*) FROM $table").query[Long].unique.transact(xa).unsafeRunSync()

  "the first run" should "follow every page and write notices and codes" in {
    val xa = database()
    val api = Api()
    api.set(
      record("D-1", reported = "20130101"),
      record("D-2", "Terminated", reported = "20150101"),
      record("D-3")
    )
    val message = feed(api.answer).run(xa).unsafeRunSync()
    message should startWith("first load: 3 recalls read, 3 new")
    (count(xa, "recall_notice"), count(xa, "recall_code"), count(xa, "recall_feed_load")) shouldBe (3, 6, 1)
    api.asked.get.unsafeRunSync().head should include("?sort=report_date:asc&limit=1000")
  }

  it should "skip and count records it cannot use" in {
    val xa = database()
    val api = Api(10)
    api.set(record(" "), record("D-1"), record("D-2", reported = "2026"))
    val message = feed(api.answer).run(xa).unsafeRunSync()
    message should include("1 without a number, 0 incomplete, 1 with a bad date")
    count(xa, "recall_notice") shouldBe 1
  }

  it should "write nothing and fail when the answer is short" in {
    val xa = database()
    val short = feed(_ => IO.pure(FakeWeb.page(List(record("D-1")), 5)))
    val error = short.run(xa).attempt.unsafeRunSync().left.map(_.getMessage)
    error shouldBe Left("openFDA: incomplete answer: 1 of 5 records")
    (count(xa, "recall_notice"), count(xa, "recall_feed_load")) shouldBe (0, 0)
  }

  it should "retry 503 and 429 and failed connections, then load" in {
    val xa = database()
    val api = Api()
    api.set(record("D-1"))
    val calls = Ref.unsafe[IO, Int](0)
    val flaky = feed(url =>
      calls.getAndUpdate(_ + 1).flatMap {
        case 0 => IO.pure(Reply(503, ""))
        case 1 => IO.pure(Reply(429, ""))
        case 2 => IO.raiseError(new java.io.IOException("reset"))
        case _ => api.answer(url)
      }
    )
    flaky.run(xa).unsafeRunSync() should startWith("first load: 1 recalls")
    calls.get.unsafeRunSync() shouldBe 4
  }

  it should "give up after the retries and not tell the key" in {
    val xa = database()
    val calls = Ref.unsafe[IO, List[String]](Nil)
    val down = feed(url => calls.update(_ :+ url).as(Reply(500, "oops")), Some("s3cret"))
    val error = down.run(xa).attempt.unsafeRunSync().left.map(_.getMessage)
    error shouldBe Left("openFDA: HTTP 500 after 0 records")
    val urls = calls.get.unsafeRunSync()
    urls.size shouldBe 4
    urls.foreach(_ should endWith("&api_key=s3cret"))
  }

  it should "not follow a next page that leads elsewhere" in {
    val away = feed(_ => IO.pure(FakeWeb.page(List(record("D-1")), 2, Some("https://example.org/x"))))
    away.run(database()).attempt.unsafeRunSync().left.map(_.getMessage) shouldBe
      Left("openFDA: the next page is not at openFDA")
  }

  "a later run" should "pick up new recalls and changes of status and class, and keep rxcui" in {
    val xa = database()
    val api = Api()
    api.set(record("D-old", reported = "20140101"), record("D-2", classification = "Not Yet Classified"))
    feed(api.answer).run(xa).unsafeRunSync()
    sql"UPDATE recall_notice SET rxcui = '42'".update.run.transact(xa).unsafeRunSync()
    // the old one has closed: it is in neither search, so it is asked for by its number
    api.set(
      record("D-old", "Terminated", reported = "20140101"),
      record("D-2", classification = "Class I"),
      record("D-3")
    )
    api.asked.set(Nil).unsafeRunSync()
    val message = feed(api.answer).run(xa).unsafeRunSync()
    message should startWith("update: 3 recalls read, 1 new, 2 changed, 0 unchanged")
    status(xa, "D-old") shouldBe ("Terminated", "Class II", Some("42"))
    status(xa, "D-2") shouldBe ("Ongoing", "Class I", Some("42"))
    val urls = api.asked.get.unsafeRunSync()
    urls.exists(_.contains("report_date:%5B20260903+TO+20270101%5D")) shouldBe true
    urls.exists(_.contains("recall_number:(%22D-old%22)")) shouldBe true
    feed(api.answer).run(xa).unsafeRunSync() should include("0 new, 0 changed, 2 unchanged")
  }

  it should "keep an open recall openFDA no longer returns, and delete nothing" in {
    val xa = database()
    val api = Api()
    api.set(record("D-1", reported = "20140101"), record("D-2"))
    feed(api.answer).run(xa).unsafeRunSync()
    api.set()
    feed(api.answer).run(xa).unsafeRunSync() should include("2 open here are no longer at openFDA")
    count(xa, "recall_notice") shouldBe 2
  }

  "reading a record" should "make the rows the pipeline publishes" in {
    val r = RecallRecord(
      Some(" D-9 "),
      Some("Class I"),
      Some("Ongoing"),
      Some("why"),
      Some(" Drug, NDC 0591-2170-19 "),
      Some("Firm"),
      Some("20261001"),
      Some("20261101"),
      Some("All lots"),
      Some("")
    )
    val read = FeedRecalls.read(r).toOption.get
    (read.number, read.productText, read.codeText, read.reportDate) shouldBe
      ("D-9", "Drug, NDC 0591-2170-19", "All lots", LocalDate.of(2026, 11, 1))
    (read.ndcs, read.lots, read.allLots, read.lotRange) shouldBe (1, 0, true, false)
    // found_at counts in the text as published
    read.codes shouldBe List(
      FeedCode("ndc11", "00591217019", Some("005912170"), "product_description", "0591-2170-19", 11)
    )
    read.sourceUrl should endWith("search=recall_number:%22D-9%22")
    FeedRecalls.read(r.copy(classification = None)) shouldBe Left(Skipped.Incomplete)
  }

  "a recorded openFDA answer" should "be read" in {
    val xa = database()
    val recorded = feed(_ => IO.pure(Reply(200, FakeWeb.resource("two.json"))))
    recorded.run(xa).unsafeRunSync() should startWith("first load: 2 recalls read, 2 new")
    status(xa, "D-321-2016")._1 shouldBe "Terminated"
    count(xa, "recall_code") should be > 0L
  }
