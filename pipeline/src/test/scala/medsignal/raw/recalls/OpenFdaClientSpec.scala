package medsignal.raw.recalls

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.util.zip.{ZipEntry, ZipOutputStream}

import scala.util.{Failure, Success, Try}

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** openFDA as the tests see it: a search answers with the pages it is given. */
object FakeOpenFda {

  val index = "https://fake/download.json"
  val enforcement = "https://fake/enforcement.json"
  val noMatches: Either[String, Array[Byte]] =
    Left("""HTTP 404: {"error": {"code": "NOT_FOUND", "message": "No matches found!"}}""")

  def bytes(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  def fixture(name: String): Array[Byte] =
    Files.readAllBytes(Paths.get(getClass.getResource(s"/I7/$name").toURI))

  def zip(content: Array[Byte]): Array[Byte] = {
    val out = new ByteArrayOutputStream()
    val z = new ZipOutputStream(out)
    z.putNextEntry(new ZipEntry("drug-enforcement.json"))
    z.write(content)
    z.closeEntry()
    z.close()
    out.toByteArray
  }

  def http(answer: PartialFunction[String, Either[String, Array[Byte]]]): Http = new Http {
    def get(url: String): Either[String, Array[Byte]] =
      answer.applyOrElse(url, (u: String) => Left(s"unexpected $u"))
  }

  def isOpen(url: String): Boolean = url.contains("search=status:")
  def isDates(url: String): Boolean = url.contains("search=report_date:")
}

class OpenFdaClientSpec extends AnyFlatSpec with Matchers with EitherValues {

  import FakeOpenFda._

  private def client(http: Http, limit: Int = 2, maxSkip: Int = 25000, key: Option[String] = None) =
    new OpenFdaClient(http, Files.createTempDirectory("i7"), "s", index, enforcement, key, limit, maxSkip)

  private def page(total: Int): Array[Byte] =
    bytes(s"""{"meta": {"results": {"total": $total}}, "results": []}""")

  behavior of "OpenFdaClient"

  it should "page until total is reached" in {
    val fake = http {
      case u if isDates(u) && u.endsWith("skip=0") => Right(fixture("api_page1.json"))
      case u if isDates(u) && u.endsWith("skip=2") => Right(fixture("api_page2.json"))
      case u if isOpen(u)                          => noMatches
    }
    val paths = client(fake).downloadSince("20240101", "20241231").value
    paths.map(p => Paths.get(p).getFileName.toString) shouldBe Seq("page-1.json", "page-2.json")
    Files.readAllBytes(Paths.get(paths.head)) shouldBe fixture("api_page1.json")
  }

  it should "split the date range when total exceeds the skip limit" in {
    val fake = http {
      case u if u.contains("20240101+TO+20240104") => Right(page(9))
      case u if u.contains("20240101+TO+20240102") => Right(page(4))
      case u if u.contains("20240103+TO+20240104") => Right(page(3))
      case u if isOpen(u)                          => Right(page(1))
    }
    val paths = client(fake, maxSkip = 4).downloadSince("20240101", "20240104").value
    paths.map(p => Paths.get(p).getFileName.toString) shouldBe (1 to 5).map(n => s"page-$n.json")
  }

  it should "fail when one day has too many records" in {
    val fake = http { case u if isDates(u) => Right(page(100)) }
    client(fake, maxSkip = 4).downloadSince("20240101", "20240102").left.value should include("too many")
  }

  it should "treat no-matches as zero records" in {
    val fake = http { case _ => noMatches }
    client(fake).downloadSince("20240101", "20240102").value shouldBe empty
    client(fake).total("20240101", "20240102").value shouldBe 0L
  }

  it should "not treat another 404 as zero records" in {
    val fake = http { case _ => Left("HTTP 404: gone") }
    client(fake).downloadSince("20240101", "20240102").isLeft shouldBe true
  }

  it should "find the bulk zip URL in download.json" in {
    client(http { case _ => Left("") }).bulkUrls(fixture("download.json")).value shouldBe
      Seq("https://download.open.fda.gov/drug/enforcement/drug-enforcement-0001-of-0001.json.zip")
  }

  it should "unzip the bulk file" in {
    val fake = http {
      case `index`                      => Right(fixture("download.json"))
      case u if u.endsWith(".json.zip") => Right(zip(fixture("bulk.json")))
    }
    val paths = client(fake).downloadBulk().value
    paths.map(p => Paths.get(p).getFileName.toString) shouldBe Seq("drug-enforcement-0001-of-0001.json")
    Files.readAllBytes(Paths.get(paths.head)) shouldBe fixture("bulk.json")
  }

  it should "send the key when there is one and keep it out of messages" in {
    val fake = http { case u if u.contains("&api_key=secret") => Left("HTTP 500: no") }
    val message = client(fake, key = Some("secret")).total("20240101", "20240102").left.value
    message should include("HTTP 500")
    message should not include "secret"
  }

  behavior of "Http"

  it should "retry 429, 5xx and broken connections, and no other refusal" in {
    def left(answers: Seq[Try[(Int, Array[Byte])]]): (Either[String, Array[Byte]], Int) = {
      val it = answers.iterator
      val result = Http.retrying(_ => it.next(), 3, _ => ()).get("u")
      (result, it.size)
    }
    val none = Array.emptyByteArray
    val ok = Success((200, bytes("x")))
    val (retried, unused) =
      left(Seq(Success((429, none)), Success((503, none)), Failure(new java.io.IOException("x")), ok))
    new String(retried.value, StandardCharsets.UTF_8) shouldBe "x"
    unused shouldBe 0
    val (refused, rest) = left(Seq(Success((400, bytes("bad"))), ok))
    refused.left.value shouldBe "HTTP 400: bad"
    rest shouldBe 1
  }
}
