package medsignal.api.shortages

import java.time.{Clock, Instant, ZoneOffset}

import scala.concurrent.duration.*

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import medsignal.api.ApiSpecBase
import org.http4s.implicits.*
import org.http4s.{Request, Uri}

class ShortageFeedSpec extends ApiSpecBase:

  ShortageRoutes.ensureTables.transact(xa).unsafeRunSync()

  private def clock(day: String) = Clock.fixed(Instant.parse(s"${day}T08:00:00Z"), ZoneOffset.UTC)

  private def source(records: List[io.circe.Json], total: Int) =
    Fixtures.Fake((_, _) => IO.pure(Reply(200, Fixtures.body(records, total))))

  private def load(openFda: OpenFda, day: String = "2027-01-01") =
    ShortageJob.load(xa, openFda, clock(day), 1.milli).attempt.unsafeRunSync()

  private def list(query: String, day: String = "2027-01-01"): ShortageList =
    val routes = ShortageRoutes.routes(xa, new NdcDirectory(None), clock(day)).orNotFound
    val response = routes.run(Request[IO](uri = Uri.unsafeFromString(s"/api/shortages$query")))
    val text = response.flatMap(_.as[String]).unsafeRunSync()
    io.circe.parser.decode[ShortageList](text).fold(e => fail(s"$text ($e)"), identity)

  private val all = Fixtures.shortages

  behavior of "the shortage load"

  it should "say it has not been loaded" in {
    (list("").loaded, list("").items) shouldBe (false, Nil)
  }

  it should "load the list, keeping one line for a repeated one, the current status winning" in {
    load(source(all, all.size)) shouldBe Right("4 shortage records loaded, 2 current")
    val shown = list("?discontinued=true")
    shown.items.map(i => (i.ndc.get, i.status)) shouldBe List(
      ("71288-723-52", "Current"),
      ("0409-2308-50", "Current"),
      ("72572-207-01", "To Be Discontinued")
    )
    list("").items should have size 2
    list("?q=midazolam").items.map(_.statusText) shouldBe List("In shortage")
    list("?q=midazolam").items.head.firstPosted.map(_.toString) shouldBe Some("2020-04-02")
    list("", "2027-01-09").stale shouldBe true
  }

  it should "put the formulary first and filter to it, by NDC or by whole words of the name" in {
    medsignal.api.site.SiteRoutes.ensureTables.transact(xa).unsafeRunSync()
    sql("INSERT INTO site_formulary VALUES (1, NULL, '00409230850', NULL)")
    sql("INSERT INTO site_formulary VALUES (2, 'bupi', NULL, NULL)")
    list("").items.head.ndc shouldBe Some("0409-2308-50")
    list("?formulary=true").items.map(_.onFormulary) shouldBe List(
      Some("This NDC product is on your formulary")
    )
    sql("INSERT INTO site_formulary VALUES (3, 'bupivacaine', NULL, NULL)")
    list("?formulary=true").items should have size 2
  }

  it should "change nothing after a partial or failed answer" in {
    load(source(all.take(1), all.size), "2027-01-02").left.map(_.getMessage).left.getOrElse("") should
      include("the list in use is unchanged")
    load(Fixtures.Fake((_, _) => IO.pure(Reply(500, "no", Some(1.milli)))), "2027-01-02").isLeft shouldBe true
    load(Fixtures.down, "2027-01-02").isLeft shouldBe true
    load(source(Nil, 0), "2027-01-02").isLeft shouldBe true
    list("").items should have size 2
    list("").asOf.map(_.take(10)) shouldBe Some("2027-01-01")
  }

  it should "no longer show a line that is gone from a complete load, and keep when it was first seen" in {
    val rest = all.filterNot(_.hcursor.get[String]("package_ndc").contains("0409-2308-50"))
    load(source(rest, rest.size), "2027-01-03").isRight shouldBe true
    val shown = list("", "2027-01-03")
    shown.items.map(_.ndc.get) shouldBe List("71288-723-52")
    shown.items.head.firstSeen.take(10) shouldBe "2027-01-01"
  }
