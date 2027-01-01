package medsignal.api.feed

import java.time.{Clock, Instant, LocalDateTime, ZoneOffset}
import java.util.UUID

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import medsignal.api.{AppConfig, Database}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class EarlyNoticesSpec extends AnyFlatSpec with Matchers:

  private val xml = FakeWeb.resource("rss.xml")

  private def items = EarlyNotices.parse(xml).fold(fail(_), identity)

  "the FDA feed" should "be read, with dates in UTC and links over https" in {
    items.size shouldBe 5
    val english = items(1)
    english.publishedAt shouldBe LocalDateTime.of(2026, 12, 31, 0, 23)
    english.link should startWith("https://www.fda.gov/safety/recalls")
    english.company shouldBe Some("Gascó Industrial Corp.")
    english.product shouldBe Some("Five Lots of Ethyl Alcohol 70% Products")
  }

  it should "keep drugs and what is unsure, and leave food out" in {
    val kept = items.filter(a => EarlyNotices.isDrug(a.title, a.summary.getOrElse(""))).map(_.title.take(5))
    kept shouldBe List("Gascó", "Gascó")
    EarlyNotices.isDrug("Firm Recalls Heparin", "heparin bags") shouldBe true
    EarlyNotices.isDrug("Undeclared sildenafil in chocolate", "") shouldBe true
    EarlyNotices.isDrug("Firm Recalls Soft Cheese", "Listeria") shouldBe false
  }

  it should "refuse a DTD and external entities" in {
    val evil = """<?xml version="1.0"?><!DOCTYPE rss [<!ENTITY x SYSTEM "file:///etc/passwd">]>
      <rss><channel><item><title>&x;</title></item></channel></rss>"""
    EarlyNotices.parse(evil).isLeft shouldBe true
  }

  it should "fail when the layout changed" in {
    EarlyNotices.parse("<html><body/></html>").isLeft shouldBe true
    EarlyNotices.parse("<rss><channel/></rss>").isLeft shouldBe true
    EarlyNotices.parse(xml.replace("pubDate", "published")).isLeft shouldBe true
    EarlyNotices.parse("not xml").isLeft shouldBe true
  }

  "the job" should "store the drug items once and keep when they were first seen" in {
    val xa = Database.transactor(
      AppConfig(
        s"jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "sa",
        "",
        0
      )
    )
    def run(day: String, reply: Reply) = new EarlyFeed(
      FakeWeb.web(_ => IO.pure(reply)),
      Clock.fixed(Instant.parse(s"2027-01-${day}T00:00:00Z"), ZoneOffset.UTC)
    ).run(xa).attempt.unsafeRunSync().left.map(_.getMessage)
    run("01", Reply(200, xml)) shouldBe Right("5 items in the FDA feed, 2 about drugs or unsure, 2 new")
    run("02", Reply(200, xml)) shouldBe Right("5 items in the FDA feed, 2 about drugs or unsure, 0 new")
    run("03", Reply(403, "")) shouldBe Left("FDA feed: HTTP 403")
    sql"SELECT COUNT(*), CAST(MAX(first_seen_at) AS VARCHAR) FROM early_notice"
      .query[(Long, String)]
      .unique
      .transact(xa)
      .unsafeRunSync() shouldBe (2L, "2027-01-01 00:00:00")
  }
