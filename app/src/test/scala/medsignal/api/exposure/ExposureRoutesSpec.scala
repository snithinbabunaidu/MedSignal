package medsignal.api.exposure

import java.nio.charset.StandardCharsets

import medsignal.api.{ApiError, ApiSpecBase}
import org.http4s.Status

/** Before the exposure table is published: the A2 schema has no `signal_exposure`. */
class ExposureUnavailableSpec extends ApiSpecBase:

  behavior of "GET /api/exposure before the table is published"

  it should "answer 404 with an ApiError, so that the page hides the column" in {
    val (status, json) = get("/api/exposure")
    status shouldBe Status.NotFound
    as[ApiError](json) shouldBe ApiError(ExposureRoutes.NotAvailable)
  }

class ExposureRoutesSpec extends ApiSpecBase:

  runScript(
    new String(getClass.getResourceAsStream("/V8/exposure.sql").readAllBytes(), StandardCharsets.UTF_8)
  )

  private def exposure(query: String): List[SignalExposure] =
    val (status, json) = get(s"/api/exposure$query")
    status shouldBe Status.Ok
    as[List[SignalExposure]](json)

  behavior of "GET /api/exposure"

  it should "return the seeded rows in the order of the signals list" in {
    exposure("") shouldBe List(
      SignalExposure("6809", "LACTIC ACIDOSIS", 2024, Some(1.2)),
      SignalExposure("1373458", "FOURNIER'S GANGRENE", 2023, Some(13.5)),
      SignalExposure("1373458", "KETOACIDOSIS", 2024, Some(22.5)),
      SignalExposure("1488564", "KETOACIDOSIS", 2024, None)
    )
  }

  it should "give an empty rate for a signal below the minimum-claims threshold" in {
    val (_, json) = get("/api/exposure")
    val row = json.asArray.toList.flatten.find(_.hcursor.get[String]("rxcui").contains("1488564"))
    row.map(_.hcursor.downField("reportsPer100kClaims").focus.exists(_.isNull)) shouldBe Some(true)
    row.flatMap(_.hcursor.get[Int]("year").toOption) shouldBe Some(2024)
  }

  it should "have no row for a signal without Part D data" in {
    exposure("").map(_.term) should not contain "PANCREATITIS"
  }

  it should "take the filters of the signals list" in {
    exposure("?class=SGLT2%20inhibitor").map(_.rxcui).toSet shouldBe Set("1373458", "1488564")
    exposure("?labeled=labeled").map(_.term) shouldBe List("LACTIC ACIDOSIS")
    exposure("?status=open") should have length 4
    exposure("?status=dismiss") shouldBe empty
  }

  it should "return 2 rows for limit=2" in {
    exposure("?limit=2").map(_.term) shouldBe List("LACTIC ACIDOSIS", "FOURNIER'S GANGRENE")
  }

  it should "answer 400 to a limit that is not a number" in {
    get("/api/exposure?limit=many")._1 shouldBe Status.BadRequest
  }
