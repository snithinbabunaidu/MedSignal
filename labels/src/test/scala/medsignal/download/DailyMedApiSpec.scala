package medsignal.download

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.util.{Failure, Success, Try}

object Fixtures:
  def path(name: String): Path = Paths.get(getClass.getResource(s"/I4/$name").toURI)
  def bytes(name: String): Array[Byte] = Files.readAllBytes(path(name))
  def text(name: String): String = new String(bytes(name), StandardCharsets.UTF_8)

class DailyMedApiSpec extends AnyFlatSpec with Matchers with EitherValues:

  behavior of "DailyMedApi"

  it should "decode a list page to refs and total pages" in {
    val (refs, pages) = DailyMedApi.decodeList(Fixtures.text("spls_page1.json")).value
    pages shouldBe 2
    refs.map(r => (r.setId, r.currentVersion, r.publishedDate)) shouldBe Seq(
      ("98258e5f-5dd0-4a3e-8eec-1600bbe4eb41", 1, "Dec 02, 2026"),
      ("5f6da02c-aec6-2129-e063-6294a90abb11", 4, "Nov 30, 2026")
    )
  }

  it should "decode history to versions in order" in {
    DailyMedApi.decodeHistory(Fixtures.text("history.json")).value.map(_.version) shouldBe Seq(47, 48, 49)
  }

  it should "refuse a history that is not complete on one page" in {
    val json = Fixtures.text("history.json").replace("\"total_pages\": 1", "\"total_pages\": 2")
    DailyMedApi.decodeHistory(json).left.value should include("2 pages")
  }

  it should "refuse a set id that is not an identifier" in {
    val json = Fixtures.text("spls_page1.json").replace("98258e5f-5dd0-4a3e-8eec-1600bbe4eb41", "../x")
    DailyMedApi.decodeList(json).isLeft shouldBe true
  }

  it should "accept a set id without dashes" in {
    val plain = "adb54fe50fcc4a01afc64aa3d3db45bb"
    val json = Fixtures.text("spls_page1.json").replace("98258e5f-5dd0-4a3e-8eec-1600bbe4eb41", plain)
    DailyMedApi.decodeList(json).value._1.head.setId shouldBe plain
  }

  it should "URL-encode an ingredient with a space" in {
    DailyMedApi.listUrl("insulin glargine", 2) should include("drug_name=insulin+glargine&")
    DailyMedApi.listUrl("insulin glargine", 2) should endWith("page=2")
  }

  it should "search by the RxNorm id with the same filters as by name" in {
    DailyMedApi.rxcuiListUrl("40254", 3) should endWith(
      "/spls.json?rxcui=40254&doctype=34391-3&pagesize=100&page=3"
    )
    DailyMedApi.listUrl("valproate", 3) should endWith(
      "/spls.json?drug_name=valproate&doctype=34391-3&pagesize=100&page=3"
    )
  }

  it should "add the marketing category to either search" in {
    DailyMedApi.brandListUrl(DailyMedApi.rxcuiListUrl("40254", 1), "C73594") should
      endWith("rxcui=40254&doctype=34391-3&pagesize=100&page=1&marketing_category_code=C73594")
  }

  behavior of "Http"

  private def counted(answers: Seq[Try[(Int, Array[Byte])]]): (Iterator[Try[(Int, Array[Byte])]], Http) =
    val it = answers.iterator
    (it, Http.retrying(_ => it.next(), _ => ()))

  it should "retry 429, 5xx and timeouts" in {
    val ok = Success((200, "x".getBytes))
    val (left, http) = counted(
      Seq(
        Success((429, Array.emptyByteArray)),
        Success((503, Array.emptyByteArray)),
        Failure(new java.net.http.HttpTimeoutException("slow")),
        ok
      )
    )
    new String(http.get("u").value) shouldBe "x"
    left.hasNext shouldBe false
  }

  it should "not retry a 404" in {
    val (left, http) =
      counted(Seq(Success((404, Array.emptyByteArray)), Success((200, Array.emptyByteArray))))
    http.get("u").left.value should startWith("HTTP 404")
    left.hasNext shouldBe true
  }

  it should "give up after the last attempt" in {
    val (left, http) = counted(Seq.fill(5)(Success((500, Array.emptyByteArray))))
    http.get("u").left.value should startWith("HTTP 500")
    left.hasNext shouldBe false
  }
