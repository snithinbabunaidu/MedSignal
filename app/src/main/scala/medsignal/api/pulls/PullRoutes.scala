package medsignal.api.pulls

import java.time.temporal.ChronoUnit
import java.time.{Clock, LocalDateTime}
import java.util.UUID

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.{Codec, Decoder}
import medsignal.api.{Respond, RouteGroup}
import medsignal.api.auth.Identity
import medsignal.api.recall.{CaseRoutes, CaseRules}
import org.http4s.{HttpRoutes, Request, Response, Status}
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** Adds a unit, or with `unitId` renames it or turns it off or on. */
final case class UnitRequest(
    unitId: Option[String],
    name: Option[String],
    active: Option[Boolean],
    user: Option[String]
) derives Codec.AsObject

/** Asks units to pull. Without `units`, every active unit is asked. */
final case class PullRequest(
    recall: String,
    units: Option[List[String]],
    dueHours: Option[Int],
    note: Option[String],
    user: Option[String]
) derives Codec.AsObject

/** The new tasks, and the units left out because they were already asked. */
final case class PullStarted(tasks: List[PullTask], skipped: List[String]) derives Codec.AsObject

/** `quantity` is what was removed; 0 means the unit looked and found none. */
final case class ConfirmRequest(quantity: Option[Int], note: Option[String], user: Option[String])
    derives Codec.AsObject

final case class CancelRequest(reason: Option[String], user: Option[String]) derives Codec.AsObject

/** Units and pull tasks: `GET/POST /api/units`, `GET/POST /api/pulls`, `POST /api/pulls/{id}/confirm` and
  * `/cancel`.
  */
object PullRoutes extends RouteGroup:

  /** The case tables and the pull tables: confirming writes to both. */
  val ensureTables: ConnectionIO[Unit] = CaseRoutes.ensureTables

  private val log = LoggerFactory.getLogger(getClass)

  private def refuse(status: Status, message: String): ConnectionIO[IO[Response[IO]]] =
    Respond.error(status, message).pure[ConnectionIO]

  private def guarded(response: IO[Response[IO]]): IO[Response[IO]] =
    response.handleErrorWith { e =>
      IO(log.error("database error", e)) *> Respond.error(Status.InternalServerError, "internal error")
    }

  private def run(xa: Transactor[IO])(work: ConnectionIO[IO[Response[IO]]]): IO[Response[IO]] =
    guarded(work.transact(xa).flatten)

  private def now(clock: Clock): LocalDateTime = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS)

  private def trimmed(text: Option[String]): Option[String] = text.map(_.trim).filter(_.nonEmpty)

  private def tooLong(text: Option[String]): Boolean = text.exists(_.length > CaseRoutes.MaxNote)

  private val LongNote = s"the note is longer than ${CaseRoutes.MaxNote} characters"

  /** Reads the body and the name to record, and refuses a blank name. */
  private def withBody[A: Decoder](request: Request[IO], shape: String, typed: A => Option[String])(
      handle: (A, String) => IO[Response[IO]]
  ): IO[Response[IO]] =
    request.attemptAs[A].value.flatMap {
      case Left(_)     => Respond.error(Status.BadRequest, s"body must be $shape")
      case Right(body) =>
        val user = Identity.name(request, typed(body).getOrElse("")).trim
        if user.isEmpty then Respond.error(Status.BadRequest, "user must not be blank")
        else handle(body, user)
    }

  private def saveUnit(request: UnitRequest, user: String, at: LocalDateTime) =
    PullStore.lock *> PullStore.units.flatMap { units =>
      val name = trimmed(request.name)
      val before = request.unitId.flatMap(id => units.find(_.unitId == id))
      def taken(wanted: HospitalUnit) =
        wanted.active && units.exists(u =>
          u.active && u.unitId != wanted.unitId && u.name.equalsIgnoreCase(wanted.name)
        )
      def save(wanted: HospitalUnit, status: Status) =
        if taken(wanted) then refuse(Status.Conflict, s"there is already a unit called ${wanted.name}")
        else PullStore.addUnit(wanted, user, at).as(Respond.json(status, wanted))

      if name.exists(_.length > PullRules.MaxUnitName) then
        refuse(Status.BadRequest, s"the name is longer than ${PullRules.MaxUnitName} characters")
      else if request.unitId.isDefined then
        before match
          case None       => refuse(Status.NotFound, "no such unit")
          case Some(unit) =>
            val wanted = HospitalUnit(
              unit.unitId,
              name.getOrElse(unit.name),
              request.active.getOrElse(unit.active)
            )
            save(wanted, Status.Ok)
      else
        name match
          case None        => refuse(Status.BadRequest, "name must not be blank")
          case Some(fresh) =>
            save(HospitalUnit(UUID.randomUUID().toString, fresh, true), Status.Created)
    }

  private def start(request: PullRequest, user: String, at: LocalDateTime) =
    val number = request.recall.trim
    val note = trimmed(request.note)
    val hours = request.dueHours.getOrElse(PullRules.DefaultDueHours)
    PullStore.lock *>
      (
        CaseRoutes.exists(number),
        CaseRoutes.events(number),
        PullStore.units,
        PullStore.ofRecall(number, at)
      ).tupled.flatMap { (known, history, units, tasks) =>
        val active = units.filter(_.active)
        val wanted = request.units.fold(active.map(_.unitId))(_.distinct)
        val chosen = wanted.flatMap(id => active.find(_.unitId == id))
        val closedAt = history.reverseIterator.find(_.step == CaseRules.Close).map(_.at)
        val last = PullRules.latest(tasks).map(t => t.unitId -> t).toMap
        val (asked, skipped) =
          chosen.partition(u => PullRules.askable(last.get(u.unitId), closedAt))

        if !known then refuse(Status.NotFound, s"no recall $number")
        else if hours < 1 || hours > PullRules.MaxDueHours then
          refuse(Status.BadRequest, s"dueHours must be from 1 to ${PullRules.MaxDueHours}")
        else if tooLong(note) then refuse(Status.BadRequest, LongNote)
        else if active.isEmpty then refuse(Status.Conflict, "there are no units yet: add one first")
        else if wanted.isEmpty then refuse(Status.BadRequest, "choose at least one unit")
        else if chosen.size != wanted.size then
          refuse(Status.BadRequest, "a chosen unit does not exist or is turned off: reload the page")
        else
          PullRules.askRefusal(history) match
            case Some(reason)          => refuse(Status.Conflict, reason)
            case None if asked.isEmpty =>
              refuse(Status.Conflict, "every chosen unit has already been asked")
            case None =>
              val due = at.plusHours(hours.toLong)
              val names = asked.map(_.name).mkString(", ")
              val units = if asked.size == 1 then "unit" else "units"
              val summary = s"Asked ${asked.size} $units to pull: $names." + note.fold("")(" " + _)
              for
                ids <- asked.traverse(PullStore.addTask(number, _, user, at, due, note))
                _ <- CaseRoutes.append(number, CaseRules.Ask, None, Some(summary), user, at)
                now <- PullStore.ofRecall(number, at)
              yield Respond.json(
                Status.Created,
                PullStarted(now.filter(t => ids.contains(t.taskId)), skipped.map(_.name))
              )
      }

  /** Records the count and, when it is the first stock found since the case was opened, a `pull` step in the
    * case, in the same transaction.
    */
  private def confirm(id: Long, quantity: Int, note: Option[String], user: String, at: LocalDateTime) =
    PullStore.lock *> PullStore.task(id, at).flatMap {
      case None       => refuse(Status.NotFound, "no such pull request")
      case Some(task) =>
        PullRules.confirmRefusal(task) match
          case Some(reason) => refuse(Status.Conflict, reason)
          case None         =>
            val recall = task.recallNumber
            val step = CaseRoutes.events(recall).flatMap { history =>
              val text = s"${task.unitName} removed $quantity: the first unit to confirm stock removed."
              CaseRoutes
                .append(recall, CaseRules.Pull, None, Some(text), user, at)
                .whenA(quantity > 0 && CaseRules.awaitsPull(history))
            }
            PullStore.addEvent(id, PullRules.Confirmed, Some(quantity), note, user, at) *>
              step *>
              PullStore.task(id, at).map(now => Respond.json(Status.Created, now))
    }

  private def cancel(id: Long, reason: String, user: String, at: LocalDateTime) =
    PullStore.lock *> PullStore.task(id, at).flatMap {
      case None       => refuse(Status.NotFound, "no such pull request")
      case Some(task) =>
        PullRules.cancelRefusal(task) match
          case Some(why) => refuse(Status.Conflict, why)
          case None      =>
            PullStore.addEvent(id, PullRules.Cancelled, None, Some(reason), user, at) *>
              PullStore.task(id, at).map(now => Respond.json(Status.Created, now))
    }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = routes(xa, Clock.systemUTC())

  def routes(xa: Transactor[IO], clock: Clock): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "units" =>
      run(xa)(PullStore.units.map(Respond.json(Status.Ok, _)))

    case request @ POST -> Root / "api" / "units" =>
      withBody[UnitRequest](request, "{unitId, name, active, user}", _.user) { (body, user) =>
        run(xa)(saveUnit(body, user, now(clock)))
      }

    case request @ GET -> Root / "api" / "pulls" =>
      val recall = request.params.get("recall").map(_.trim).filter(_.nonEmpty)
      request.params.getOrElse("state", "open") match
        case state @ ("open" | "all") =>
          val at = now(clock)
          run(xa)(recall.fold(PullStore.all(at))(PullStore.ofRecall(_, at)).map { tasks =>
            Respond.json(Status.Ok, if state == "all" then tasks else tasks.filter(PullRules.open))
          })
        case _ => Respond.error(Status.BadRequest, "state must be open or all")

    case request @ POST -> Root / "api" / "pulls" =>
      withBody[PullRequest](request, "{recall, units, dueHours, note, user}", _.user) { (body, user) =>
        Respond.published(xa, "recall_notice", "recall_code")(start(body, user, now(clock)))
      }

    case request @ POST -> Root / "api" / "pulls" / LongVar(id) / "confirm" =>
      withBody[ConfirmRequest](request, "{quantity, note, user}", _.user) { (body, user) =>
        val note = trimmed(body.note)
        body.quantity match
          case Some(q) if q >= 0 && q <= PullRules.MaxQuantity =>
            if tooLong(note) then Respond.error(Status.BadRequest, LongNote)
            else run(xa)(confirm(id, q, note, user, now(clock)))
          case _ =>
            Respond.error(
              Status.BadRequest,
              s"quantity must be a whole number from 0 to ${PullRules.MaxQuantity}"
            )
      }

    case request @ POST -> Root / "api" / "pulls" / LongVar(id) / "cancel" =>
      withBody[CancelRequest](request, "{reason, user}", _.user) { (body, user) =>
        trimmed(body.reason) match
          case None                      => Respond.error(Status.BadRequest, "say why in reason")
          case reason if tooLong(reason) => Respond.error(Status.BadRequest, LongNote)
          case Some(reason)              => run(xa)(cancel(id, reason, user, now(clock)))
      }
  }
