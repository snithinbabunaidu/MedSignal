package medsignal.api.triage

import java.sql.Timestamp
import java.time.{Clock, LocalDateTime}
import java.util.UUID

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.{Respond, RouteGroup, TriageDecision, TriageRequest}
import medsignal.api.auth.Identity
import org.http4s.{HttpRoutes, Status}
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.dsl.io.*

/** `POST /api/triage`: appends one triage event. Events are never updated or deleted.
  * `GET /api/triage?rxcui=&term=`: every event of one signal, newest first.
  */
object TriageRoutes extends RouteGroup:

  val Decisions: Set[String] = Set("review", "escalate", "dismiss")

  /** Why a signal may be dismissed. `other` needs a note. */
  val Reasons: Set[String] = Set(
    "known_effect",
    "explained_by_condition",
    "explained_by_other_drugs",
    "duplicate_reports",
    "too_little_information",
    "not_clinically_relevant",
    "other"
  )

  private object RxcuiQ extends QueryParamDecoderMatcher[String]("rxcui")
  private object TermQ extends QueryParamDecoderMatcher[String]("term")

  /** The request with `term` upper-cased and trimmed, or why it is refused. */
  def validate(r: TriageRequest): Either[String, TriageRequest] =
    if !Decisions.contains(r.decision) then
      Left(s"decision must be one of ${Decisions.toList.sorted.mkString(", ")}")
    else if r.user.trim.isEmpty then Left("user must not be blank")
    else if r.rxcui.trim.isEmpty || r.term.trim.isEmpty then Left("rxcui and term must not be blank")
    else
      val note = r.note.map(_.trim).filter(_.nonEmpty)
      val reason = r.reason.map(_.trim).filter(_ => r.decision == "dismiss")
      if r.decision == "dismiss" && !reason.exists(Reasons.contains) then
        Left(s"to dismiss, reason must be one of ${Reasons.toList.sorted.mkString(", ")}")
      else if reason.contains("other") && note.isEmpty then Left("the reason 'other' needs a note")
      else
        Right(
          r.copy(
            rxcui = r.rxcui.trim,
            term = r.term.trim.toUpperCase,
            user = r.user.trim,
            note = note,
            reason = reason
          )
        )

  /** The signal's cases now, or nothing when there is no such signal. */
  def signalCases(rxcui: String, term: String): ConnectionIO[Option[Long]] =
    sql"SELECT a FROM signal WHERE rxcui = $rxcui AND term = $term".query[Long].option

  def insert(r: TriageRequest, cases: Long, clock: Clock): ConnectionIO[TriageDecision] =
    val id = UUID.randomUUID().toString
    val at = Timestamp.valueOf(LocalDateTime.now(clock))
    sql"""INSERT INTO triage_event (event_id, rxcui, term, decision, note, user_name, decided_at, reason, cases)
          VALUES ($id, ${r.rxcui}, ${r.term}, ${r.decision}, ${r.note}, ${r.user}, $at, ${r.reason}, $cases)""".update.run
      .as(
        TriageDecision(
          id,
          r.rxcui,
          r.term,
          r.decision,
          r.note,
          r.user,
          at.toLocalDateTime.toString,
          r.reason,
          Some(cases)
        )
      )

  def history(rxcui: String, term: String): ConnectionIO[List[TriageDecision]] =
    sql"""SELECT event_id, rxcui, term, decision, note, user_name, decided_at, reason, cases FROM triage_event
          WHERE rxcui = $rxcui AND term = $term ORDER BY decided_at DESC, event_id DESC"""
      .query[
        (String, String, String, String, Option[String], String, Timestamp, Option[String], Option[Long])
      ]
      .map((id, r, t, d, note, user, at, reason, cases) =>
        TriageDecision(id, r, t, d, note, user, at.toLocalDateTime.toString, reason, cases)
      )
      .to[List]

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = routes(xa, Clock.systemUTC())

  def routes(xa: Transactor[IO], clock: Clock): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "triage" :? RxcuiQ(rxcui) +& TermQ(term) =>
      Respond.published(xa, "triage_event")(
        history(rxcui.trim, term.trim.toUpperCase).map(Respond.json(Status.Ok, _))
      )
    case request @ POST -> Root / "api" / "triage" =>
      request.attemptAs[TriageRequest].value.flatMap {
        case Left(_) =>
          Respond.error(Status.BadRequest, "body must be {rxcui, term, decision, note, user, reason}")
        case Right(body) =>
          validate(body.copy(user = Identity.name(request, body.user))) match
            case Left(message) => Respond.error(Status.BadRequest, message)
            case Right(valid)  =>
              Respond.published(xa, "signal", "triage_event")(
                signalCases(valid.rxcui, valid.term).flatMap {
                  case None =>
                    Respond
                      .error(Status.NotFound, s"no signal ${valid.rxcui} ${valid.term}")
                      .pure[ConnectionIO]
                  case Some(cases) => insert(valid, cases, clock).map(Respond.json(Status.Created, _))
                }
              )
      }
  }
