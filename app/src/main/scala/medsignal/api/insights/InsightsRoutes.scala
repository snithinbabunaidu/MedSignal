package medsignal.api.insights

import scala.util.Try

import cats.effect.IO
import doobie.*
import io.circe.Encoder
import medsignal.api.{Respond, RouteGroup}
import org.http4s.{HttpRoutes, Response, Status}
import org.http4s.dsl.io.*

/** The read-only endpoints of the Insights page, all under `/api/insights/`:
  *
  *   - `GET overview`: the headline counts, the labeled and triage breakdowns, open recalls by classification
  *     and the coverage of the optional tables
  *   - `GET classes`: signals by drug class
  *   - `GET drugs?limit=`: the drugs with the most signals (default 10, at most 100)
  *   - `GET reactions?limit=`: the reactions that are a signal for the most drugs
  *   - `GET first-flagged`: signals by the quarter they were first flagged in
  *   - `GET quarters`: the cases behind the signals by quarter
  *   - `GET growing?limit=&minCases=`: the signals that grew most over four quarters (default at least 50
  *     cases)
  *   - `GET seriousness`: signals in ten bands of the share of serious reports
  *
  * They answer 503 before the first publish, like the other endpoints.
  */
object InsightsRoutes extends RouteGroup:

  val DefaultLimit: Int = 10
  val MaxLimit: Int = 100
  val DefaultMinCases: Long = 50L

  /** The tables `Columns.notes` joins. */
  private val noteTables: Seq[String] =
    Seq("term_category", "set_aside", "pair_flag", "term_group", "signal_priority")

  private object LimitQ extends OptionalQueryParamDecoderMatcher[String]("limit")
  private object MinCasesQ extends OptionalQueryParamDecoderMatcher[String]("minCases")

  /** A whole number of at least 1, the default when absent, or `None` when the text is not such a number. */
  def wholeNumber(text: Option[String], default: Long): Option[Long] =
    text match
      case None    => Some(default)
      case Some(t) => Try(t.trim.toLong).toOption.filter(_ >= 1L)

  private def limited(text: Option[String])(answer: Int => IO[Response[IO]]): IO[Response[IO]] =
    wholeNumber(text, DefaultLimit.toLong) match
      case None    => Respond.error(Status.BadRequest, "limit must be a whole number of at least 1")
      case Some(n) => answer(n.min(MaxLimit.toLong).toInt)

  private def answer[A: Encoder](xa: Transactor[IO], tables: String*)(
      query: ConnectionIO[A]
  ): IO[Response[IO]] =
    Respond.published(xa, tables*)(query.map(Respond.json(Status.Ok, _)))

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "insights" / "overview" =>
      answer(xa, "drug", "signal", "triage_event")(InsightsQueries.overview)
    case GET -> Root / "api" / "insights" / "classes" =>
      answer(xa, "drug", "signal", "triage_event")(InsightsQueries.classes)
    case GET -> Root / "api" / "insights" / "drugs" :? LimitQ(n) =>
      limited(n)(limit => answer(xa, "drug", "signal")(InsightsQueries.drugs(limit)))
    case GET -> Root / "api" / "insights" / "reactions" :? LimitQ(n) =>
      limited(n)(limit => answer(xa, "signal" +: noteTables*)(InsightsQueries.reactions(limit)))
    case GET -> Root / "api" / "insights" / "first-flagged" =>
      answer(xa, "signal")(InsightsQueries.firstFlagged)
    case GET -> Root / "api" / "insights" / "quarters" =>
      answer(xa, "adverse_event_stat")(InsightsQueries.quarters)
    case GET -> Root / "api" / "insights" / "growing" :? LimitQ(n) +& MinCasesQ(m) =>
      wholeNumber(m, DefaultMinCases) match
        case None => Respond.error(Status.BadRequest, "minCases must be a whole number of at least 1")
        case Some(minCases) =>
          limited(n)(limit =>
            answer(xa, Seq("drug", "signal", "triage_event") ++ noteTables*)(
              InsightsQueries.growing(minCases, limit)
            )
          )
    case GET -> Root / "api" / "insights" / "seriousness" =>
      answer(xa, "signal")(InsightsQueries.seriousness)
  }
