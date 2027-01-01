package medsignal.api.shortages

import java.time.{Clock, Instant, ZoneOffset}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import io.circe.parser.decode
import medsignal.api.ApiSpecBase
import org.http4s.implicits.*
import org.http4s.{Request, Status, Uri}

class AlternativesSpec extends ApiSpecBase:

  private val clock = Clock.fixed(Instant.parse("2027-01-01T08:00:00Z"), ZoneOffset.UTC)

  publishRecalls()
  ShortageRoutes.ensureTables.transact(xa).unsafeRunSync()

  private def recall(number: String, text: String, ndcs: Int): Unit =
    sql(s"""INSERT INTO recall_notice VALUES ('$number', NULL, 'Class I', 'Ongoing', 'glass', '$text',
          'Lot: X1234', 'f', DATE '2026-11-25', 'u', $ndcs, 1, FALSE, FALSE)""")

  private def code(number: String, ndc11: String): Unit =
    sql(s"""INSERT INTO recall_code VALUES ('$number', 'ndc11', '$ndc11', '${ndc11.take(9)}',
          'product_description', '$ndc11', 0)""")

  recall("D-0200-2027", "Vancomycin Hydrochloride for Injection, 1.25 g", 1)
  code("D-0200-2027", "55150047110")
  recall("D-2", "Vancomycin 500 mg", 1)
  code("D-2", "68462095551")
  recall("D-3", "Vancomycin injection, no code given", 0)
  sql("""INSERT INTO shortage VALUES ('s', 'Vancomycin', NULL, NULL, '25021-148-30', '250210148', 'Current',
        'Limited Availability', NULL, NULL, NULL, NULL, NULL, NULL, TIMESTAMP '2027-01-01 00:00:00',
        TIMESTAMP '2027-01-01 00:00:00', TRUE)""")
  sql("INSERT INTO shortage_load VALUES (TIMESTAMP '2027-01-01 00:00:00', 1, NULL)")

  private def ask(query: String, openFda: Option[OpenFda] = Some(Fixtures.directory)): (Status, String) =
    val routes = ShortageRoutes.routes(xa, new NdcDirectory(openFda, clock), clock).orNotFound
    val response =
      routes.run(Request[IO](uri = Uri.unsafeFromString(s"/api/alternatives$query"))).unsafeRunSync()
    (response.status, response.as[String].unsafeRunSync())

  private def answer(query: String, openFda: Option[OpenFda] = Some(Fixtures.directory)): Alternatives =
    val (status, text) = ask(query, openFda)
    status shouldBe Status.Ok
    decode[Alternatives](text).fold(e => fail(s"$text ($e)"), identity)

  private def listed(a: Alternatives) =
    a.groups.flatMap(_.tiers).flatMap(t => t.makers.flatMap(_.products).map(p => t.`match` -> p.productNdc))

  behavior of "the other products"

  it should "list the same ingredient, form and route, the same strength first, each marked" in {
    val a = answer("?recall=D-0200-2027")
    a.note should startWith("Same ingredient, form and route")
    a.groups.flatMap(_.recalled).map(_.productNdc) shouldBe List("55150-471")
    a.groups.head.recalled.head.recalls.map(_.recallNumber) shouldBe List("D-0200-2027")
    // no capsule, no kit, no bulk powder, not the recalled product itself
    listed(a) shouldBe List(
      "same_strength" -> "25021-148",
      "same_amount" -> "68083-596",
      "other_strength" -> "68462-955",
      "other_strength" -> "68462-956"
    )
    val products = a.groups.head.tiers.flatMap(_.makers).flatMap(_.products).map(p => p.productNdc -> p).toMap
    products("25021-148").shortage.map(_.statusText) shouldBe Some("In shortage")
    products("68462-955").recalls.map(_.recallNumber) shouldBe List("D-2")
    products("68083-596").recalls shouldBe Nil
    a.openWithoutNdc.map(_.recallNumber) shouldBe List("D-3")
  }

  it should "answer from the cache when openFDA cannot be reached" in {
    listed(answer("?ndc=55150-471-10", Some(Fixtures.down))) should have size 4
    listed(answer("?ndc=55150-471-10", None)) should have size 4
  }

  it should "say so when the product cannot be looked up" in {
    val a = answer("?ndc=11111-2222-01", Some(Fixtures.down))
    a.groups shouldBe Nil
    a.messages.head should include("could not be looked up")
  }

  it should "search by ingredient name, each form apart, and never another drug" in {
    val a = answer("?name=vancomycin")
    a.groups.map(_.dosageForm.get).toSet shouldBe
      Set("INJECTION, POWDER, LYOPHILIZED, FOR SOLUTION", "CAPSULE")
    a.groups.map(_.ingredients).distinct shouldBe List("VANCOMYCIN HYDROCHLORIDE")
    answer("?name=vanco").groups shouldBe Nil
  }

  it should "ask for a name when the recall has no NDC" in {
    val a = answer("?recall=D-3")
    a.groups shouldBe Nil
    a.messages.head should include("no readable NDC")
  }

  it should "refuse a request it cannot read" in {
    ask("")._1 shouldBe Status.BadRequest
    ask("?ndc=5515047110")._1 shouldBe Status.BadRequest
    ask("?recall=D-9")._1 shouldBe Status.NotFound
  }

  behavior of "strengths"

  it should "compare amounts without guessing" in {
    def match_(a: String, b: String) =
      Strength.compare(List(Ingredient("X", Some(a))), List(Ingredient("X", Some(b))))
    match_("1 g/20mL", "1000 mg/20mL") shouldBe Match.SameStrength
    match_("1.25 g/1", "1.25 g/25mL") shouldBe Match.SameAmount
    match_("1 g/200mL", "1 g/20mL") shouldBe Match.OtherStrength
    match_("500 mg/10mL", "1 g/20mL") shouldBe Match.OtherStrength
  }
