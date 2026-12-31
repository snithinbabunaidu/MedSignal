package medsignal.api.stock

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.Json
import io.circe.syntax.*
import medsignal.api.ApiSpecBase
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.circe.*

class StockRoutesSpec extends ApiSpecBase:

  StockRoutes.ensureTables.transact(xa).unsafeRunSync()

  private def post(kind: String, csv: String, user: String = "zb"): (Status, Json) =
    call(
      Request[IO](Method.POST, Uri.unsafeFromString(s"/api/site/$kind"))
        .withEntity(UploadRequest(user, s"$kind.csv", csv).asJson)
    )

  private def stock: List[StockRow] = as[List[StockRow]](get("/api/site/stock")._2)

  behavior of "the site lists"

  it should "start empty" in {
    as[SiteSummary](get("/api/site")._2) shouldBe SiteSummary(None, None)
    stock shouldBe empty
  }

  it should "store a stock list and say who loaded it" in {
    val (status, json) = post("stock", "ndc,lot\n0591-2170-19,AB12\n0591-2170-05,\n")
    status shouldBe Status.Created
    as[SiteUpload](json).rows shouldBe 2
    stock.map(r => (r.ndc, r.lot)) shouldBe List(("00591217019", Some("AB12")), ("00591217005", None))
    as[SiteSummary](get("/api/site")._2).stock.map(u => (u.fileName, u.user)) shouldBe Some(
      ("stock.csv", "zb")
    )
  }

  it should "keep the list in use when a new file is refused" in {
    val (status, json) = post("stock", "ndc\n0591-2170-19\nbad\n")
    status shouldBe Status.BadRequest
    as[UploadRefused](json).lines.map(_.line) shouldBe List(3)
    stock should have size 2
  }

  it should "replace the list with the next file" in {
    post("stock", "ndc\n12345-6789-01\n")._1 shouldBe Status.Created
    stock.map(_.ndc) shouldBe List("12345678901")
  }

  it should "give formulary names their rxcui and count the unknown ones" in {
    val (status, json) = post("formulary", "name\nMetformin\nnot a drug\n")
    status shouldBe Status.Created
    as[SiteUpload](json).unmatched shouldBe 1
    val rows = as[List[FormularyRow]](get("/api/site/formulary")._2)
    rows.map(_.rxcui.isDefined) shouldBe List(true, false)
    stock should have size 1
  }

  it should "answer 400 to a blank user or another body" in {
    post("stock", "ndc\n12345-6789-01\n", " ")._1 shouldBe Status.BadRequest
    call(Request[IO](Method.POST, Uri.unsafeFromString("/api/site/stock")).withEntity(Json.obj()))._1 shouldBe
      Status.BadRequest
  }
