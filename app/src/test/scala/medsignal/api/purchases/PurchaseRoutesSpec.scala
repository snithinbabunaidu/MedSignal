package medsignal.api.purchases

import java.time.{Clock, Instant, LocalDate, ZoneOffset}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import medsignal.api.ApiSpecBase
import medsignal.api.impact.{Answer, Impact}
import medsignal.api.shortages.NdcDirectory
import medsignal.api.site.{SiteRoutes, UploadRefused, UploadRequest}
import org.http4s.{HttpApp, Method, Request, Status, Uri}
import org.http4s.circe.*

class PurchaseRoutesSpec extends ApiSpecBase:

  SiteRoutes.ensureTables.transact(xa).unsafeRunSync()
  PurchaseRoutes.ensureTables.transact(xa).unsafeRunSync()

  private val today = LocalDate.of(2026, 12, 31)
  private val clock = Clock.fixed(Instant.parse("2026-12-31T10:00:00Z"), ZoneOffset.UTC)
  private val fixed: HttpApp[IO] = PurchaseRoutes.routes(xa, clock).orNotFound

  private def send(request: Request[IO]): (Status, Json) =
    val response = fixed.run(request).unsafeRunSync()
    (response.status, parse(response.as[String].unsafeRunSync()).toOption.get)

  private def fetch(path: String) = send(Request[IO](Method.GET, Uri.unsafeFromString(path)))

  private def post(path: String, csv: String, user: String = "zb") =
    send(
      Request[IO](Method.POST, Uri.unsafeFromString(path))
        .withEntity(UploadRequest(user, "f.csv", csv).asJson)
    )

  private def recall(number: String, cls: String, date: String, product: String, ndcs: Int) =
    sql(s"""INSERT INTO recall_notice VALUES ('$number', NULL, '$cls', 'Ongoing', 'reason', '$product',
             'Lot AB1234', 'Firm', DATE '$date', 'u', $ndcs, 1, FALSE, FALSE)""")

  private def code(number: String, ndc: String) =
    sql(s"""INSERT INTO recall_code VALUES ('$number', 'ndc11', '$ndc', '${ndc.take(9)}',
             'product_description', '$ndc', 0)""")

  private def lot(number: String, value: String) =
    sql(s"INSERT INTO recall_code VALUES ('$number', 'lot', '$value', NULL, 'code_info', '$value', 4)")

  private val File =
    "NDC,Description,Lot,Invoice Date,Qty\n" +
      "00591-2170-19,ALPHADRUG TAB 10MG,AB1234,2026-06-01,2\n" +
      "00002-3227-30,BETADRUG TAB 5MG,ZZ9999,2026-06-01,1\n" +
      "50242-040-62,GAMMADRUG VIAL,AB1234,2020-01-01,1\n" +
      "60505-0247-01,DELTADRUG CAP 1MG,AB1234,2026-07-01,1\n" +
      "60505-0247-01,DELTADRUG CAP 1MG,AB1234,2026-07-01,1\n"

  private def page(query: String = ""): ImpactPage = as[ImpactPage](fetch(s"/api/impact$query")._2)

  behavior of "purchases and site impact"

  it should "answer 503 for the list before recalls are published, and take purchases anyway" in {
    fetch("/api/impact")._1 shouldBe Status.ServiceUnavailable
    SiteImpact.open.transact(xa).unsafeRunSync() shouldBe Nil
  }

  it should "preview without storing, then store, and count a line only once" in {
    publishRecalls()
    val preview = as[PurchasePreview](post("/api/purchases/preview", File)._2)
    (preview.ok, preview.lines, preview.oldLines, preview.alreadyStored) shouldBe (true, 5, 1, 0)
    as[PurchaseSummary](fetch("/api/purchases")._2).lines shouldBe 0

    val (status, json) = post("/api/purchases", File)
    status shouldBe Status.Created
    val first = as[PurchaseUpload](json)
    (first.added, first.duplicates) shouldBe (5, 0) // two equal lines of one file are two purchases
    val again = as[PurchaseUpload](post("/api/purchases", File)._2)
    (again.added, again.duplicates) shouldBe (0, 5)
    val summary = as[PurchaseSummary](fetch("/api/purchases")._2)
    (summary.lines, summary.oldLines, summary.recentLines, summary.uploads.size) shouldBe (5, 1, 4, 2)
  }

  it should "refuse a bad file whole, and a blank name" in {
    val (status, json) = post("/api/purchases", "NDC\n00591217019\n5.0E+10\n")
    status shouldBe Status.BadRequest
    as[UploadRefused](json).lines.map(_.line) shouldBe List(3)
    post("/api/purchases", "NDC,Patient\n00591217019,x\n")._1 shouldBe Status.BadRequest
    post("/api/purchases", "NDC\n00591217019\n", user = " ")._1 shouldBe Status.BadRequest
    as[PurchaseSummary](fetch("/api/purchases")._2).lines shouldBe 5
  }

  it should "rank affected, then cannot tell, formulary only last, and no match apart" in {
    recall("D-AFF", "Class II", "2026-01-01", "Alphadrug tablets", 1)
    code("D-AFF", "00591217019")
    lot("D-AFF", "AB1234")
    recall("D-NOLOT", "Class I", "2026-02-01", "Betadrug tablets", 1)
    code("D-NOLOT", "00002322730")
    lot("D-NOLOT", "AB1234")
    // bought only long ago, and on the formulary
    recall("D-OLD", "Class I", "2026-03-01", "Gammadrug injection", 1)
    code("D-OLD", "50242004062")
    // no NDC at all: found by the drug's name in the invoice description
    recall("D-NAME", "Class III", "2026-04-01", "Deltadrug capsules", 0)
    call(
      Request[IO](Method.POST, Uri.unsafeFromString("/api/site/formulary"))
        .withEntity(UploadRequest("zb", "f.csv", "name,ndc\nGammadrug,50242-040-62\n").asJson)
    )._1 shouldBe Status.Created

    val all = page()
    all.recalls.map(r => (r.recall.recallNumber, r.recall.answer, r.notBought)) shouldBe List(
      ("D-AFF", Answer.Affected, false),
      ("D-NAME", Answer.Affected, false),
      ("D-OLD", Answer.CannotTell, true),
      ("D-NOLOT", Answer.NoMatch, false)
    )
    all.totals shouldBe Totals(2, 1, 1)
    val old = all.recalls(2).recall
    old.why should include("No matching purchase was found")
    old.why should include("1 older purchase line")
    old.items.map(_.source) shouldBe List("formulary")
    all.recalls.head.recall.items.head.lot shouldBe Some("AB1234")
    all.recalls.head.recall.evidence.map(_.found) shouldBe Some("AB1234")
    SiteImpact.open.transact(xa).unsafeRunSync().map(_.recallNumber) should contain("D-AFF")
  }

  it should "give the same list without narrowing" in {
    val narrow = SiteImpact.concerns(today).transact(xa).unsafeRunSync()
    narrow shouldBe SiteImpact.concerns(today, narrow = Narrow.No).transact(xa).unsafeRunSync()
  }

  it should "count old purchases again when the age allows them" in {
    val answers = SiteImpact.concerns(today, months = 120).transact(xa).unsafeRunSync()
    answers.find(_.recall.recallNumber == "D-OLD").map(c => (c.notBought, c.recall.items.size)) shouldBe
      Some((false, 2))
  }

  it should "find a recall without NDC whichever way the salt is written" in {
    recall("D-SALT", "Class I", "2026-05-01", "Hydromorphone Hydrochloride Injection", 0)
    val found = List("HYDROmorphone HCl Injection", "Hydromorphone Hydrochloride Injection, USP").map {
      text =>
        post("/api/purchases", s"NDC,Description,Lot\n,\"$text\",ZZ0001\n")._1 shouldBe Status.Created
        page("?q=D-SALT").recalls.head.recall
    }
    found.map(_.answer) shouldBe List(Answer.CannotTell, Answer.CannotTell)
    found.last.items.size shouldBe 2
  }
  it should "filter by answer, class and text, and page" in {
    page("?answer=no_match").recalls.map(_.recall.recallNumber) shouldBe List("D-NOLOT")
    page("?class=Class%20I").total shouldBe 3
    page("?q=0591-2170").recalls.map(_.recall.recallNumber) shouldBe List("D-AFF")
    page("?q=betadrug").totals shouldBe Totals(0, 0, 1)
    val second = page("?limit=1&offset=1")
    (second.total, second.recalls.map(_.recall.recallNumber)) shouldBe (5, List("D-NAME"))
    fetch("/api/impact?answer=safe")._1 shouldBe Status.BadRequest
    fetch("/api/impact?limit=x")._1 shouldBe Status.BadRequest
  }

  it should "answer for one recall as the list does, and say when nothing was compared" in {
    def one(number: String) = as[ImpactOne](fetch(s"/api/impact/$number")._2)
    page("?limit=500").recalls.foreach(row => one(row.recall.recallNumber).found shouldBe Some(row))
    one("D-AFF").found.map(_.recall.answer) shouldBe Some(Answer.Affected)
    sql("""INSERT INTO recall_notice VALUES ('D-SHUT', NULL, 'Class I', 'Terminated', 'r', 'ALPHADRUG', 'c',
          'Firm', DATE '2026-05-01', 'u', 0, 0, FALSE, FALSE)""")
    (one("D-SHUT").open, one("D-SHUT").found) shouldBe (false, None)
    one("D-NONE").open shouldBe false
  }

  // D-0002-2027: one product bought with another lot, the other on the formulary and never bought
  it should "not let a bought product's no match cover one that was never bought" in {
    recall("D-0002-2027", "Class II", "2026-05-01", "Epsilondrug and Zetadrug", 1)
    code("D-0002-2027", "24385000605")
    code("D-0002-2027", "50804011001")
    lot("D-0002-2027", "AB1234")
    post(
      "/api/purchases",
      "NDC,Description,Lot,Invoice Date\n24385-0006-05,EPSILONDRUG,QQ000999,2026-06-01\n"
    )
    call(
      Request[IO](Method.POST, Uri.unsafeFromString("/api/site/formulary"))
        .withEntity(UploadRequest("zb", "f.csv", "name,ndc\n,50804-0110-01\n").asJson)
    )._1 shouldBe Status.Created

    val one = as[ImpactOne](fetch("/api/impact/D-0002-2027")._2).found.get
    (one.recall.answer, one.notBought) shouldBe (Answer.CannotTell, false)
    one.recall.items.map(i => (i.source, i.answer)) shouldBe
      List(("purchase", Answer.NoMatch), ("formulary", Answer.CannotTell))
    one.recall.why should include("No matching purchase was found")
    page("?q=D-0002-2027").recalls.map(_.recall) shouldBe List(one.recall)
  }

  // D-0004-2026 gives no NDC
  it should "report a line with no description, by its lot and by the directory's name" in {
    recall("D-0004-2026", "Class I", "2026-05-02", "Etadrug injection", 0)
    lot("D-0004-2026", "C2427010")
    post("/api/purchases", "NDC,Lot,Invoice Date\n99999-9999-99,C2427010,2026-06-02\n")
    def found = as[ImpactOne](fetch("/api/impact/D-0004-2026")._2).found.map(_.recall)
    found.map(r => (r.answer, r.why)) shouldBe Some((Answer.CannotTell, Impact.NoNameLot))
    // another lot: nothing found, and the page is told that this line could not be compared
    recall("D-0005-2026", "Class I", "2026-05-02", "Thetadrug injection", 0)
    lot("D-0005-2026", "C9999999")
    def one(number: String) = as[ImpactOne](fetch(s"/api/impact/$number")._2)
    (one("D-0005-2026").found, one("D-0005-2026").unnamed) shouldBe (None, 1)
    one("D-AFF").unnamed shouldBe 0
    SiteImpact.concerns(today).transact(xa).unsafeRunSync() shouldBe
      SiteImpact.concerns(today, narrow = Narrow.No).transact(xa).unsafeRunSync()

    NdcDirectory.ensureTables.transact(xa).unsafeRunSync()
    sql("""INSERT INTO ndc_product (ndc9, found, generic_name, finished, fetched_at)
             VALUES ('999999999', TRUE, 'Etadrug Hydrochloride', TRUE, TIMESTAMP '2026-12-01 00:00:00')""")
    found.map(r => (r.answer, r.why)) shouldBe Some((Answer.Affected, Impact.NameAndLot))
  }
