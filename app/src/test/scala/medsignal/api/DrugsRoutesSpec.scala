package medsignal.api

import org.http4s.Status

class DrugsRoutesSpec extends ApiSpecBase:

  behavior of "GET /api/drugs/{rxcui}"

  it should "return the drug, its signals, counts and labeled reactions" in {
    val (status, json) = get("/api/drugs/6809")
    status shouldBe Status.Ok
    val detail = as[DrugDetail](json)
    detail.drug shouldBe Drug("6809", "metformin", Some("Hospital common"), onFormulary = true)
    detail.signals.map(_.term) shouldBe List("LACTIC ACIDOSIS", "PANCREATITIS")
    detail.countsByQuarter.map(_.quarter) shouldBe List("2024Q1", "2024Q2")
    detail.labeledReactions.map(_.term) shouldBe List("LACTIC ACIDOSIS", "PANCREATITIS")
  }

  it should "answer 404 to an unknown rxcui" in {
    val (status, json) = get("/api/drugs/0")
    status shouldBe Status.NotFound
    as[ApiError](json).error should include("0")
  }

  it should "give sectionsSearched as a JSON array" in {
    val first = get("/api/drugs/6809")._2.hcursor.downField("signals").downArray
    first.downField("sectionsSearched").focus.flatMap(_.asArray).map(_.flatMap(_.asString)) shouldBe
      Some(Vector("34066-1", "34084-4"))
  }
