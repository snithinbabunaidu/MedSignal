package medsignal.api.recalls

import cats.effect.IO
import doobie.*
import doobie.implicits.*
import medsignal.api.{Columns, Recall, Respond, RouteGroup}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*

/** `GET /api/recalls?status=open`: recalls of formulary drugs, newest report first. `status=open` means not
  * closed: S5 stores openFDA's text, `Ongoing` for an open recall and `Completed` or `Terminated` for a
  * closed one. Any other `status` value is matched without regard to case. `unresolved=true` returns the
  * recalls no drug was found for instead.
  */
object RecallsRoutes extends RouteGroup:

  val Closed: List[String] = List("completed", "terminated")

  private object StatusQ extends OptionalQueryParamDecoderMatcher[String]("status")
  private object UnresolvedQ extends OptionalQueryParamDecoderMatcher[Boolean]("unresolved")

  def query(status: Option[String], unresolved: Boolean): ConnectionIO[List[Recall]] =
    val scope = if unresolved then fr"rxcui IS NULL" else fr"on_formulary = TRUE"
    val byStatus = status.map(_.trim.toLowerCase).map {
      case "open" =>
        fr"LOWER(status) NOT IN (" ++ Fragment.const(Closed.map(c => s"'$c'").mkString(", ")) ++ fr")"
      case other => fr"LOWER(status) = $other"
    }
    (fr"SELECT" ++ Columns.recall ++ fr"FROM recall" ++ Fragments.whereAndOpt(Some(scope), byStatus) ++
      fr"ORDER BY report_date DESC, recall_number")
      .query[Columns.RecallColumns]
      .map(Columns.toRecall)
      .to[List]

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "recalls" :? StatusQ(s) +& UnresolvedQ(u) =>
      Respond.published(xa, "recall")(query(s, u.getOrElse(false)).map(Respond.json(Status.Ok, _)))
  }
