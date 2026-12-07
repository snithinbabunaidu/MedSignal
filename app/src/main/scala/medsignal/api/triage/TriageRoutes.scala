package medsignal.api.triage

import java.sql.Timestamp
import java.time.{Clock, LocalDateTime}
import java.util.UUID

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.{Respond, RouteGroup, TriageDecision, TriageRequest}
import org.http4s.{HttpRoutes, Status}
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.dsl.io.*

/** `POST /api/triage`: appends one triage event. Events are never updated or deleted. */
object TriageRoutes extends RouteGroup:

  val Decisions: Set[String] = Set("review", "escalate", "dismiss")

  /** The request with `term` upper-cased and trimmed, or why it is refused. */
  def validate(r: TriageRequest): Either[String, TriageRequest] =
    if !Decisions.contains(r.decision) then
      Left(s"decision must be one of ${Decisions.toList.sorted.mkString(", ")}")
    else if r.user.trim.isEmpty then Left("user must not be blank")
    else if r.rxcui.trim.isEmpty || r.term.trim.isEmpty then Left("rxcui and term must not be blank")
    else Right(r.copy(rxcui = r.rxcui.trim, term = r.term.trim.toUpperCase, user = r.user.trim))

  def signalExists(rxcui: String, term: String): ConnectionIO[Boolean] =
    sql"SELECT COUNT(*) FROM signal WHERE rxcui = $rxcui AND term = $term".query[Long].unique.map(_ > 0L)

  def insert(r: TriageRequest, clock: Clock): ConnectionIO[TriageDecision] =
    val id = UUID.randomUUID().toString
    val at = Timestamp.valueOf(LocalDateTime.now(clock))
    sql"""INSERT INTO triage_event (event_id, rxcui, term, decision, note, user_name, decided_at)
          VALUES ($id, ${r.rxcui}, ${r.term}, ${r.decision}, ${r.note}, ${r.user}, $at)""".update.run
      .as(TriageDecision(id, r.rxcui, r.term, r.decision, r.note, r.user, at.toLocalDateTime.toString))

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = routes(xa, Clock.systemUTC())

  def routes(xa: Transactor[IO], clock: Clock): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case request @ POST -> Root / "api" / "triage" =>
      request.attemptAs[TriageRequest].value.flatMap {
        case Left(_) => Respond.error(Status.BadRequest, "body must be {rxcui, term, decision, note, user}")
        case Right(body) =>
          validate(body) match
            case Left(message) => Respond.error(Status.BadRequest, message)
            case Right(valid)  =>
              Respond.published(xa, "signal", "triage_event")(
                signalExists(valid.rxcui, valid.term).flatMap {
                  case false =>
                    Respond
                      .error(Status.NotFound, s"no signal ${valid.rxcui} ${valid.term}")
                      .pure[ConnectionIO]
                  case true => insert(valid, clock).map(Respond.json(Status.Created, _))
                }
              )
      }
  }
