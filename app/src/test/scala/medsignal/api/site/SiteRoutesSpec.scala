package medsignal.api.site

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.Json
import io.circe.syntax.*
import medsignal.api.ApiSpecBase
import org.http4s.{Method, Request, Status, Uri}
import org.http4s.circe.*

class SiteRoutesSpec extends ApiSpecBase:

  SiteRoutes.ensureTables.transact(xa).unsafeRunSync()

  private def post(csv: String, user: String = "zb"): (Status, Json) =
    call(
      Request[IO](Method.POST, Uri.unsafeFromString("/api/site/formulary"))
        .withEntity(UploadRequest(user, "f.csv", csv).asJson)
    )

  private def lines: List[FormularyRow] = as[List[FormularyRow]](get("/api/site/formulary")._2)

  behavior of "the site formulary"

  it should "start empty" in {
    as[SiteSummary](get("/api/site")._2) shouldBe SiteSummary(None)
    lines shouldBe empty
  }

  it should "store a formulary, give names their rxcui and say who loaded it" in {
    val (status, json) = post("name\nMetformin\nnot a drug\n")
    status shouldBe Status.Created
    as[SiteUpload](json).unmatched shouldBe 1
    lines.map(_.rxcui.isDefined) shouldBe List(true, false)
    as[SiteSummary](get("/api/site")._2).formulary.map(u => (u.fileName, u.user)) shouldBe Some(
      ("f.csv", "zb")
    )
  }

  it should "keep the list in use when a new file is refused" in {
    val (status, json) = post("ndc\n0591-2170-19\nbad\n")
    status shouldBe Status.BadRequest
    as[UploadRefused](json).lines.map(_.line) shouldBe List(3)
    lines should have size 2
  }

  it should "replace the list with the next file" in {
    post("ndc\n12345-6789-01\n")._1 shouldBe Status.Created
    lines.map(_.ndc) shouldBe List(Some("12345678901"))
  }

  it should "answer 400 to a blank user or another body" in {
    post("name\nx\n", " ")._1 shouldBe Status.BadRequest
    call(
      Request[IO](Method.POST, Uri.unsafeFromString("/api/site/formulary")).withEntity(Json.obj())
    )._1 shouldBe
      Status.BadRequest
  }
