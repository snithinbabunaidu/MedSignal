package medsignal.api.ai

import java.sql.Timestamp
import java.time.{Clock, LocalDateTime}

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.{Respond, RouteGroup}
import medsignal.api.auth.Identity
import org.http4s.{HttpRoutes, Request, Response, Status}
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.dsl.io.*

/** `GET /api/ai/drugs/{rxcui}`: how much of the label the AI read and what it found, with every decision.
  * `GET /api/ai/signals`: the signals where the AI and the rules differ, waiting and decided.
  * `GET /api/ai/health`: how the reading went, and its scores. `POST /api/ai/decisions`: appends a
  * pharmacist's answer under the signed-in name. No answer changes a signal.
  *
  * Before the pipeline publishes a reading, the reads answer `available: false`.
  */
object AiRoutes extends RouteGroup:

  val ensureTables: ConnectionIO[Unit] = AiStore.ensureTables

  /** Every table the ranked rows are read from. */
  private val SignalTables = List(
    "drug",
    "term_category",
    "set_aside",
    "pair_flag",
    "term_group",
    "signal_priority"
  )

  private val NoReading = DrugReading(available = false, None, Nil)
  private val NoList = ReviewList(available = false, Nil, Nil)
  private val NoHealth = ReadingHealth(available = false, AiRules.summary(Nil), Nil)

  def drugReading(rxcui: String): ConnectionIO[DrugReading] =
    AiStore.published.flatMap {
      case false => NoReading.pure[ConnectionIO]
      case true  =>
        (AiStore.labelRead(rxcui), AiStore.findings(rxcui), AiStore.decisions(rxcui)).mapN {
          (read, findings, decisions) =>
            val history = decisions.groupBy(_.term)
            DrugReading(
              available = true,
              read.map(r => LabelReadView(r, AiRules.state(r))),
              findings.map(f => AiRules.view(f, history.getOrElse(f.term, Nil)))
            )
        }
    }

  val reviewList: ConnectionIO[ReviewList] =
    (AiStore.published, medsignal.api.Database.tablesExist(SignalTables*)).tupled.flatMap {
      case (true, true) =>
        (AiStore.differing, AiStore.allDecisions).mapN { (rows, decisions) =>
          val history = decisions.groupBy(d => (d.rxcui, d.term))
          val judged =
            rows.map((row, f) => (row, f, AiRules.standing(f, history.getOrElse((f.rxcui, f.term), Nil))))
          ReviewList(
            available = true,
            judged.collect { case (row, f, None) => WaitingSignal(row, f.comparison) },
            judged.collect { case (_, f, Some(d)) =>
              DecidedSignal(f.rxcui, f.term, d.decision, d.user, d.decidedAt)
            }
          )
        }
      case _ => NoList.pure[ConnectionIO]
    }

  val health: ConnectionIO[ReadingHealth] =
    AiStore.published.flatMap {
      case false => NoHealth.pure[ConnectionIO]
      case true  =>
        (AiStore.labelReads, AiStore.scores)
          .mapN((reads, scores) => ReadingHealth(available = true, AiRules.summary(reads), scores))
    }

  private def refusal(status: Status, message: String): ConnectionIO[IO[Response[IO]]] =
    Respond.error(status, message).pure[ConnectionIO]

  private def record(
      request: DecisionRequest,
      user: String,
      clock: Clock
  ): ConnectionIO[IO[Response[IO]]] =
    AiStore.finding(request.rxcui, request.term).flatMap {
      case None =>
        refusal(Status.NotFound, s"the AI has no finding for ${request.rxcui} ${request.term}")
      case Some(f) if !AiRules.disagrees(f.comparison) =>
        refusal(Status.BadRequest, "The rules and the AI agree, so there is nothing to decide.")
      case Some(f) if AiRules.key(f) != request.key =>
        refusal(
          Status.Conflict,
          "The label reading changed after this page was loaded. Reload it and check again."
        )
      case Some(f) =>
        val at = Timestamp.valueOf(LocalDateTime.now(clock))
        AiStore
          .insert(f, request.decision, request.note, user, at)
          .map(Respond.json(Status.Created, _))
    }

  private def decide(xa: Transactor[IO], request: Request[IO], clock: Clock): IO[Response[IO]] =
    // the name recorded is the signed-in one; there is no way to type one
    Identity.of(request) match
      case None      => Respond.error(Status.Unauthorized, "Sign in first.")
      case Some(who) =>
        request.attemptAs[DecisionRequest].value.flatMap {
          case Left(_) =>
            Respond.error(Status.BadRequest, "body must be {rxcui, term, decision, note, key}")
          case Right(body) =>
            AiRules.validate(body) match
              case Left(message) => Respond.error(Status.BadRequest, message)
              case Right(valid)  =>
                Respond.published(xa, "ai_finding", "signal", "ai_review_event")(
                  record(valid, who.name, clock)
                )
        }

  private def read[A: io.circe.Encoder](xa: Transactor[IO])(query: ConnectionIO[A]): IO[Response[IO]] =
    Respond.published(xa)(query.map(Respond.json(Status.Ok, _)))

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = routes(xa, Clock.systemUTC())

  def routes(xa: Transactor[IO], clock: Clock): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "ai" / "drugs" / rxcui        => read(xa)(drugReading(rxcui))
    case GET -> Root / "api" / "ai" / "signals"              => read(xa)(reviewList)
    case GET -> Root / "api" / "ai" / "health"               => read(xa)(health)
    case request @ POST -> Root / "api" / "ai" / "decisions" => decide(xa, request, clock)
  }
