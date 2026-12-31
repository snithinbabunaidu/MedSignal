package medsignal.api.site

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.Codec
import medsignal.api.{Respond, RouteGroup}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*

/** What was looked through, and what was found.
  *
  * @param ndcOnlyLines
  *   formulary lines that give only an NDC: they cannot find a recall that names none
  */
final case class Watched(
    formularyLines: Int,
    ndcOnlyLines: Int,
    openRecalls: Int,
    openWithoutNdc: Int,
    recalls: List[WatchedRecall]
) derives Codec.AsObject

/** `GET /api/watched`: the published open recalls of the drugs on the site's formulary, worked out on each
  * request, so a new upload counts at once.
  */
object WatchRoutes extends RouteGroup:

  private val Batch = 1000

  private[api] val Open = fr"LOWER(status) NOT IN ('completed', 'terminated')"

  private[api] val NoticeColumns =
    fr"""SELECT recall_number, rxcui, classification, status, reason, product_text,
    code_text, firm, report_date, source_url, ndcs, lots, all_lots, lot_range FROM recall_notice"""

  private val CodeColumns =
    fr"SELECT recall_number, kind, code, field, found, found_at FROM recall_code"

  private def inBatches[A](values: List[String])(
      query: NonEmptyList[String] => ConnectionIO[List[A]]
  ): ConnectionIO[List[A]] =
    values
      .grouped(Batch)
      .toList
      .flatTraverse(NonEmptyList.fromList(_).fold(List.empty[A].pure[ConnectionIO])(query))

  private def codes(ndcs: List[String]): ConnectionIO[List[NoticeCode]] =
    val products = ndcs.map(_.take(9)).distinct
    val tens = ndcs.flatMap(Watch.tenDigitForms).distinct
    (
      inBatches(products)(p =>
        (CodeColumns ++ fr"WHERE" ++ Fragments.in(fr"product", p)).query[NoticeCode].to[List]
      ),
      inBatches(tens)(t =>
        (CodeColumns ++ fr"WHERE kind = 'ndc10' AND" ++ Fragments.in(fr"code", t)).query[NoticeCode].to[List]
      )
    ).mapN(_ ++ _)

  val query: ConnectionIO[Watched] =
    for
      formulary <- sql"SELECT line_no, name, ndc, rxcui FROM site_formulary".query[FormularyRow].to[List]
      found <- codes(formulary.flatMap(_.ndc).distinct)
      open <- (NoticeColumns ++ fr"WHERE" ++ Open).query[Notice].to[List]
    yield Watched(
      formulary.size,
      formulary.count(f => f.name.isEmpty && f.rxcui.isEmpty),
      open.size,
      open.count(_.ndcs == 0),
      Watch.recalls(formulary, open, found)
    )

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] { case GET -> Root / "api" / "watched" =>
    Respond.published(xa, "recall_notice", "recall_code")(query.map(Respond.json(Status.Ok, _)))
  }
