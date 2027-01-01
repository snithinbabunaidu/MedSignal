package medsignal.api.feed

import java.nio.charset.StandardCharsets.UTF_8

import scala.concurrent.duration.*

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import io.circe.Json
import io.circe.syntax.*

/** openFDA and fda.gov as the tests see them: no network. */
object FakeWeb:

  def web(answer: String => IO[Reply]): Web = new Web(answer, 0.millis, 3, 0.millis)

  def resource(name: String): String =
    new String(getClass.getResourceAsStream(s"/feed/$name").readAllBytes(), UTF_8)

  def record(
      number: String,
      status: String = "Ongoing",
      classification: String = "Class II",
      reported: String = "20261201",
      codeInfo: String = "Lot AB123",
      product: String = "Drug 500 mg tablets, NDC 0591-2170-19"
  ): Json =
    Json.obj(
      "recall_number" -> number.asJson,
      "status" -> status.asJson,
      "classification" -> classification.asJson,
      "reason_for_recall" -> "Impurity".asJson,
      "product_description" -> product.asJson,
      "recalling_firm" -> "Firm".asJson,
      "recall_initiation_date" -> "20261101".asJson,
      "report_date" -> reported.asJson,
      "code_info" -> codeInfo.asJson
    )

  def page(records: List[Json], total: Int, next: Option[String] = None): Reply =
    val meta = Json.obj("results" -> Json.obj("total" -> total.asJson))
    Reply(200, Json.obj("meta" -> meta, "results" -> records.asJson).noSpaces, next)

  val NoMatch: Reply = Reply(404, """{"error":{"code":"NOT_FOUND","message":"No matches found!"}}""")

  /** openFDA holding `records`, answering the searches the feed makes, `size` records a page. */
  final class Api(size: Int = 2):

    val records: Ref[IO, List[Json]] = Ref.unsafe(Nil)
    val asked: Ref[IO, List[String]] = Ref.unsafe(Nil)

    private def field(j: Json, name: String): String = j.hcursor.get[String](name).getOrElse("")

    private def matching(url: String, all: List[Json]): List[Json] =
      if url.contains("search=status") then all.filter(field(_, "status") == "Ongoing")
      else if url.contains("search=report_date") then
        val range = "%5B(\\d{8})\\+TO\\+(\\d{8})%5D".r.findFirstMatchIn(url).get
        all.filter { j =>
          val d = field(j, "report_date")
          d >= range.group(1) && d <= range.group(2)
        }
      else if url.contains("search=recall_number") then
        all.filter(j => url.contains(s"%22${field(j, "recall_number")}%22"))
      else all

    def answer(url: String): IO[Reply] =
      for
        _ <- asked.update(_ :+ url)
        all <- records.get
      yield
        val found = matching(url, all)
        val skip = "&page=(\\d+)".r.findFirstMatchIn(url).fold(0)(_.group(1).toInt)
        val next = Option.when(skip + size < found.size)(
          url.replaceAll("&page=\\d+", "") + s"&page=${skip + size}"
        )
        if found.isEmpty then NoMatch else page(found.slice(skip, skip + size), found.size, next)

    def set(values: Json*): Unit = records.set(values.toList).unsafeRunSync()
