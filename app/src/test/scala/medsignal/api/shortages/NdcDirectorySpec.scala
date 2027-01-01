package medsignal.api.shortages

import java.time.{Clock, Instant, ZoneOffset}

import scala.concurrent.duration.*

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import medsignal.api.ApiSpecBase

class NdcDirectorySpec extends ApiSpecBase:

  private def at(day: String) = Clock.fixed(Instant.parse(s"${day}T08:00:00Z"), ZoneOffset.UTC)

  private def product(directory: NdcDirectory, ndc: String) =
    NdcLookup.product(directory, xa, ndc).unsafeRunSync()

  behavior of "the NDC directory"

  it should "write an 11-digit NDC in every form the directory may use" in {
    Ndc.writtenForms("004090001") shouldBe List("00409-0001", "0409-0001", "00409-001")
    Ndc.nine("0409-2308") shouldBe Some("004092308")
    Ndc.eleven("55150-471-10") shouldBe Some("55150047110")
    Ndc.nine("0409230850") shouldBe None
  }

  it should "answer nothing, not fail, before its table exists and offline" in {
    product(new NdcDirectory(None), "55150047110") shouldBe None
    product(new NdcDirectory(Some(Fixtures.down)), "55150047110") shouldBe None
    NdcLookup.product(xa, "not an ndc").unsafeRunSync() shouldBe None
  }

  it should "ask once and then answer from the cache, also offline" in {
    NdcDirectory.ensureTables.transact(xa).unsafeRunSync()
    val openFda = Fixtures.directory
    val first = product(new NdcDirectory(Some(openFda), at("2027-01-01")), "55150047110")
    first.map(p => (p.ndc9, p.labeler, p.strength)) shouldBe
      Some(("551500471", Some("Eugia US LLC"), Some("1.25 g/25mL")))
    product(new NdcDirectory(Some(openFda), at("2027-02-01")), "55150047110") shouldBe first
    openFda.calls.get shouldBe 1
    product(new NdcDirectory(None, at("2028-01-01")), "55150047110") shouldBe first
  }

  it should "ask again after 90 days, and keep the old answer when that fails" in {
    val openFda = Fixtures.directory
    product(new NdcDirectory(Some(openFda), at("2027-05-01")), "55150047110") should not be empty
    openFda.calls.get shouldBe 1
    product(new NdcDirectory(Some(Fixtures.down), at("2027-09-01")), "55150047110") should not be empty
  }

  it should "keep an unknown NDC for 7 days" in {
    val openFda = Fixtures.directory
    product(new NdcDirectory(Some(openFda), at("2027-01-01")), "99999999901") shouldBe None
    product(new NdcDirectory(Some(openFda), at("2027-01-07")), "99999999901") shouldBe None
    openFda.calls.get shouldBe 1
    product(new NdcDirectory(Some(openFda), at("2027-01-09")), "99999999901") shouldBe None
    openFda.calls.get shouldBe 2
  }

  it should "not take another product's record for this one" in {
    val wrong = Fixtures.Fake((_, _) => IO.pure(Reply(200, Fixtures.body(Fixtures.products.take(1), 1))))
    product(new NdcDirectory(Some(wrong), at("2027-01-01")), "11111222201") shouldBe None
  }

  it should "give up after its time limit" in {
    val slow = Fixtures.Fake((_, _) => IO.sleep(5.seconds).as(Reply(404, "{}")))
    val directory = new NdcDirectory(Some(slow), at("2027-01-01"), lookupTimeout = 50.millis)
    product(directory, "33333444401") shouldBe None
  }
