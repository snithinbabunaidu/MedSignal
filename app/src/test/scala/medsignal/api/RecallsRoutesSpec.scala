package medsignal.api

import org.http4s.Status

class RecallsRoutesSpec extends ApiSpecBase:

  private def recalls(query: String): List[Recall] =
    val (status, json) = get(s"/api/recalls$query")
    status shouldBe Status.Ok
    as[List[Recall]](json)

  behavior of "GET /api/recalls"

  it should "return the 2 open recalls of formulary drugs for status=open, newest first" in {
    recalls("?status=open").map(_.recallNumber) shouldBe List("D-0002-2024", "D-0001-2024")
  }

  it should "return every recall of formulary drugs without a status" in {
    recalls("").map(_.recallNumber) shouldBe List("D-0002-2024", "D-0001-2024", "D-0003-2023")
  }

  it should "match another status without regard to case" in {
    recalls("?status=TERMINATED").map(_.recallNumber) shouldBe List("D-0003-2023")
  }

  it should "return only recalls without an rxcui for unresolved=true" in {
    recalls("?unresolved=true").map(r => (r.recallNumber, r.rxcui)) shouldBe List(("D-0004-2024", None))
  }

  it should "carry the drug's name, and none for an unresolved recall" in {
    recalls("?status=open").map(_.drugName) shouldBe List(Some("canagliflozin"), Some("metformin"))
    recalls("?unresolved=true").map(_.drugName) shouldBe List(None)
  }
