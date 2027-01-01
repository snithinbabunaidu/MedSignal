package medsignal.api.shortages

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

import cats.effect.IO
import io.circe.Json
import io.circe.parser.parse

/** Answers from the recorded files, and counts what was asked. */
object Fixtures:

  def text(name: String): String =
    new String(getClass.getResourceAsStream(s"/shortages/$name").readAllBytes(), StandardCharsets.UTF_8)

  private def records(name: String): List[Json] =
    parse(text(name)).toOption.flatMap(_.hcursor.get[List[Json]]("results").toOption).getOrElse(Nil)

  val shortages: List[Json] = records("shortages.json")
  val products: List[Json] = records("ndc-vancomycin.json")

  def body(found: List[Json], total: Int): String =
    Json
      .obj(
        "meta" -> Json.obj(
          "last_updated" -> Json.fromString("2026-12-31"),
          "results" -> Json.obj("total" -> Json.fromInt(total))
        ),
        "results" -> Json.fromValues(found)
      )
      .noSpaces

  /** Answers every request with the same reply, or as `answer` says. */
  final class Fake(answer: (String, Map[String, String]) => IO[Reply]) extends OpenFda:
    val calls = new AtomicInteger(0)

    def get(path: String, params: List[(String, String)]): IO[Reply] =
      IO(calls.incrementAndGet()) *> answer(path, params.toMap)

  def directory: Fake = Fake { (_, params) =>
    val search = params("search")
    def field(r: Json, name: String) = r.hcursor.get[String](name).toOption
    val found =
      if search.startsWith("product_ndc") then
        products.filter(r => field(r, "product_ndc").exists(n => search.contains(s"\"$n\"")))
      else
        products.filter(r =>
          r.hcursor.downField("active_ingredients").values.toList.flatten.exists { i =>
            i.hcursor
              .get[String]("name")
              .toOption
              .exists(n => search.toUpperCase.contains(n.toUpperCase.split(" ").head))
          }
        )
    IO.pure(if found.isEmpty then Reply(404, "{}") else Reply(200, body(found, found.size)))
  }

  def down: Fake = Fake((_, _) => IO.raiseError(new java.io.IOException("no network")))
