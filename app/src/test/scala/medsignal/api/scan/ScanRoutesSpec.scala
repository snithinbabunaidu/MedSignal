package medsignal.api.scan

import java.time.{Clock, Instant, ZoneOffset}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.Json
import io.circe.parser.parse
import medsignal.api.ApiSpecBase
import medsignal.api.feed.RecallFeedJob
import medsignal.api.impact.{Answer, Impact}
import medsignal.api.shortages.NdcProduct
import org.http4s.*

class ScanRoutesSpec extends ApiSpecBase:

  private val Ten = "0409123401"
  private val Ndc = "00409123401"
  private val G = Gtin.fourteen(Ten)

  private val products = Map(
    Ndc -> NdcProduct("004091234", None, Some("Vancomycin"), Some("Hospira"), None, None, None),
    "55555000101" -> NdcProduct("555550001", Some("Cefazin"), Some("cefazolin"), None, None, None, None)
  )

  private val clock = Clock.fixed(Instant.parse("2027-01-01T10:00:00Z"), ZoneOffset.UTC)

  private lazy val own = ScanRoutes.routes(xa, clock, ndc => IO.pure(products.get(ndc))).orNotFound

  ScanRoutes.ensureTables.transact(xa).unsafeRunSync()
  ScanRoutes.ensureTables.transact(xa).unsafeRunSync()

  private def send(params: (String, String)*): (Status, Json) =
    val uri = params.foldLeft(Uri.unsafeFromString("/api/check"))((u, p) => u.withQueryParam(p._1, p._2))
    val response = own.run(Request[IO](Method.GET, uri)).unsafeRunSync()
    val body = response.as[String].unsafeRunSync()
    (response.status, parse(body).fold(e => fail(s"not JSON: $body ($e)"), identity))

  private def check(params: (String, String)*): CheckResult =
    val (status, json) = send(params*)
    status shouldBe Status.Ok
    as[CheckResult](json)

  private def recall(
      number: String,
      product: String,
      codeText: String,
      ndcs: Int,
      status: String = "Ongoing"
  ) =
    sql(
      s"""INSERT INTO recall_notice VALUES ('$number', NULL, 'Class I', '$status', 'Particulates', '$product',
            '$codeText', 'Maker', DATE '2026-12-16', 'https://www.accessdata.fda.gov/x', $ndcs, 1, FALSE, FALSE)"""
    )

  private def code(number: String, kind: String, value: String) =
    val product = if kind == "ndc11" then s"'${value.take(9)}'" else "NULL"
    sql(s"INSERT INTO recall_code VALUES ('$number', '$kind', '$value', $product, 'code_info', '$value', 0)")

  private def feedRan(at: String) =
    sql(s"""INSERT INTO job_run (name, ran_at, ok, message)
            VALUES ('${RecallFeedJob.name}', TIMESTAMP '$at', TRUE, 'ok')""")

  behavior of "the package check"

  it should "answer 503 before any recall is loaded" in {
    send("code" -> "0409-1234-01")._1 shouldBe Status.ServiceUnavailable
    publishRecalls()
    send("code" -> "0409-1234-01")._1 shouldBe Status.ServiceUnavailable
  }

  it should "answer affected for a scanned vial of a recalled lot, with the recall's words" in {
    recall("D-1", "Vancomycin Injection, NDC 0409-1234-01", "Lot AB4711", 1)
    code("D-1", "ndc11", Ndc)
    code("D-1", "lot", "AB4711")
    recall("D-2", "Cefazolin for Injection", "Lot CZ900", 0)
    code("D-2", "lot", "CZ900")
    recall("D-3", "Vancomycin old", "Lot AB4711", 1, status = "Terminated")
    code("D-3", "ndc11", Ndc)

    val r = check("code" -> s"]d201${G}1727083110AB4711")
    (r.answer, r.findings.map(_.recallNumber)) shouldBe (Answer.Affected, List("D-1"))
    r.findings.head.evidence.map(_.found) shouldBe Some("AB4711")
    r.findings.head.recall.classification shouldBe "Class I"
    (r.item.ndc, r.item.lot, r.item.expiry, r.item.expired) shouldBe
      (Some(Ndc), Some("AB4711"), Some("2027-08-31"), false)
    r.product.flatMap(_.genericName) shouldBe Some("Vancomycin")
    (r.openRecalls, r.openWithoutNdc, r.asOf) shouldBe (2, 1, Some("2026-12-16"))
    r.item.ndcForms should have size 3
    r.warnings should not contain ScanRoutes.ThreeForms
    r.warnings.exists(_.contains("2026-12-16")) shouldBe true
  }

  it should "answer cannot tell for a recall found by name that has no readable codes" in {
    recall("D-9", "Vancomycin Injection, all sizes", "See the letter", 0)
    val r = check("code" -> s"]d201${G}1727083110ZZ9999")
    r.answer shouldBe Answer.CannotTell
    r.findings.map(_.recallNumber) should contain("D-9")
    sql("DELETE FROM recall_notice WHERE recall_number = 'D-9'")
  }

  it should "find a recall written with only the ten digits" in {
    recall("D-4", "Heparin", "Lot H1234", 1)
    code("D-4", "ndc10", "1234567890")
    check("code" -> Gtin.upc("1234567890"), "lot" -> "H1234").answer shouldBe Answer.Affected
    check("code" -> "01234-5678-90", "lot" -> "H1234").answer shouldBe Answer.Affected
  }

  it should "warn when a barcode's ten digits meet recalls under two different NDCs" in {
    recall("D-5", "Drug A", "Lot A5555", 1)
    code("D-5", "ndc11", "07777077701")
    recall("D-6", "Drug B", "Lot B6666", 1)
    code("D-6", "ndc11", "77770077701")
    code("D-5", "lot", "A5555")
    code("D-6", "lot", "B6666")
    val r = check("code" -> Gtin.upc("7777077701"), "lot" -> "B6666")
    (r.answer, r.item.ndc) shouldBe (Answer.Affected, None)
    r.findings.map(f => (f.recallNumber, f.answer)) shouldBe
      List(("D-6", Answer.Affected), ("D-5", Answer.NoMatch))
    r.warnings should contain(ScanRoutes.ThreeForms)
    sql("DELETE FROM recall_notice WHERE recall_number IN ('D-5', 'D-6')")
  }

  it should "answer cannot tell without a lot, and ask for it" in {
    val r = check("code" -> "0409-1234-01")
    (r.answer, r.needsLot, r.findings.head.why) shouldBe (Answer.CannotTell, true, Impact.NoLotGiven)
  }

  it should "answer no match for another lot, and warn about recalls without an NDC when no name is known" in {
    val known = check("code" -> "0409-1234-01", "lot" -> "ZZ9999")
    (known.answer, known.needsLot, known.findings.map(_.answer)) shouldBe
      (Answer.NoMatch, false, List(Answer.NoMatch))
    known.warnings should not contain ScanRoutes.noName(1)

    val unknown = check("code" -> "99999-9999-99", "lot" -> "ZZ9999")
    (unknown.answer, unknown.findings) shouldBe (Answer.NoMatch, Nil)
    unknown.warnings should contain(ScanRoutes.noName(1))
  }

  it should "find a recall without an NDC by the product's name, typed or looked up" in {
    val looked = check("code" -> "55555-0001-01", "lot" -> "CZ900")
    (looked.answer, looked.findings.map(_.recallNumber)) shouldBe (Answer.Affected, List("D-2"))
    check("name" -> "cefazolin", "lot" -> "CZ900").answer shouldBe Answer.Affected
    check("name" -> "cefazolin").answer shouldBe Answer.CannotTell
    check("name" -> "100% pure").answer shouldBe Answer.NoMatch
  }

  it should "not give no match for a lot read from a barcode that lost its separator" in {
    val r = check("code" -> s"01${G}1727083110ZZ2199")
    (r.answer, r.needsLot, r.item.lot, r.item.lotsPossible) shouldBe
      (Answer.CannotTell, true, None, List("ZZ2199", "ZZ"))
    r.warnings should contain(ScanRoutes.LotUnclear)
    // a lot that may be the recalled one is enough to say affected
    check("code" -> s"01${G}10AB471121X9").answer shouldBe Answer.Affected
    // the typed lot settles it
    check("code" -> s"01${G}1727083110ZZ2199", "lot" -> "ZZ2199").answer shouldBe Answer.NoMatch
  }

  it should "not drop a recalled lot when the typed lot differs from the barcode's" in {
    val r = check("code" -> s"(01)$G(10)AB4711", "lot" -> "ZZ9999")
    r.answer shouldBe Answer.Affected
    r.warnings.exists(_.contains("was typed")) shouldBe true
    check("code" -> s"(01)$G(10)QQ0000", "lot" -> "ZZ9999").answer shouldBe Answer.CannotTell
  }

  it should "say when the package is expired" in {
    val r = check("code" -> s"(01)$G(17)261130(10)ZZ9999")
    r.item.expired shouldBe true
    r.warnings.exists(_.contains("past its expiry")) shouldBe true
  }

  it should "refuse what it cannot read, in plain words, and fall back to a typed name" in {
    val (status, json) = send("code" -> "hello")
    status shouldBe Status.BadRequest
    as[CheckRefused](json).hint should include("NDC")
    as[CheckRefused](send("code" -> "]d21727083110AB4711")._2).lot shouldBe Some("AB4711")
    send()._1 shouldBe Status.BadRequest
    send("lot" -> "A1")._1 shouldBe Status.BadRequest
    send("name" -> "x" * 301)._1 shouldBe Status.BadRequest
    val byName = check("code" -> "]d21727083110CZ900", "name" -> "Cefazolin")
    byName.answer shouldBe Answer.Affected
    byName.warnings.exists(_.contains("drug name only")) shouldBe true
  }

  it should "warn that the data is old when the feed has not run lately" in {
    sql("""CREATE TABLE IF NOT EXISTS job_run (run_no BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
          name VARCHAR NOT NULL, ran_at TIMESTAMP NOT NULL, ok BOOLEAN NOT NULL, message VARCHAR NOT NULL)""")
    feedRan("2026-12-20 00:00:00")
    val old = check("code" -> "99999-9999-99")
    old.asOf shouldBe Some("2026-12-20")
    old.warnings.exists(_.contains("last updated on 2026-12-20")) shouldBe true
    feedRan("2027-01-01 06:00:00")
    check("code" -> "99999-9999-99").warnings.exists(_.contains("Recall data")) shouldBe false
  }

  it should "keep every check, newest first" in {
    check("code" -> "0409-1234-01", "lot" -> "AB4711")
    val events = as[List[CheckEvent]](get("/api/checks?limit=2")._2)
    events should have size 2
    (events.head.ndc, events.head.lot, events.head.answer, events.head.recalls) shouldBe
      (Some(Ndc), Some("AB4711"), "affected", List("D-1"))
    events.head.at should startWith("2027-01-01")
    as[List[CheckEvent]](get("/api/checks")._2).size should be > 10
    get("/api/checks?limit=0")._1 shouldBe Status.BadRequest
  }

  it should "not wait for a slow or failing product lookup" in {
    val slow = ScanRoutes
      .routes(xa, clock, ndc => if ndc == Ndc then IO.never else IO.raiseError(new RuntimeException("x")))
      .orNotFound
    val uri = Uri.unsafeFromString(s"/api/check?code=${Gtin.upc(Ten)}&lot=AB4711")
    val response = slow.run(Request[IO](Method.GET, uri)).unsafeRunSync()
    response.status shouldBe Status.Ok
    response.as[String].unsafeRunSync() should include("\"affected\"")
  }

  // D-0279-2017 gives no NDC and writes "Pyridoxine HCL"; the directory writes "Hydrochloride"
  it should "find a recall whose salt is written another way, and say when no name is known" in {
    recall("D-0279-2017", "Pyridoxine HCL 100 mg/ml, (30 ML).", "Lot C2427010", 0)
    code("D-0279-2017", "lot", "C2427010")
    check("name" -> "Pyridoxine Hydrochloride").findings.map(_.recallNumber) should contain("D-0279-2017")

    val unnamed = check("code" -> "99999-9999-99", "lot" -> "C2427010")
    (unnamed.answer, unnamed.findings.map(_.why)) shouldBe (Answer.CannotTell, List(Impact.NoNameLot))
    unnamed.warnings.exists(_.contains("Enter the drug name")) shouldBe true
    sql("DELETE FROM recall_notice WHERE recall_number = 'D-0279-2017'")
  }
