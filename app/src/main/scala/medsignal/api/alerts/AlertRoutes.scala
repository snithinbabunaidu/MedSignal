package medsignal.api.alerts

import java.net.URI
import java.time.temporal.ChronoUnit
import java.time.{Clock, LocalDateTime}

import scala.util.Try

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.Codec
import medsignal.api.auth.Identity
import medsignal.api.{Respond, RouteGroup}
import org.http4s.{HttpRoutes, Request, Response, Status}
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** One alert with its state and history. `link` is the page to open next. */
final case class AlertView(
    alertId: String,
    kind: String,
    recallNumber: Option[String],
    classification: String,
    answer: Option[String],
    title: String,
    detail: String,
    raisedAt: String,
    dueAt: String,
    state: String,
    acknowledgedBy: Option[String],
    acknowledgedAt: Option[String],
    assignedTo: Option[String],
    link: Option[String],
    events: List[AlertEvent]
) derives Codec.AsObject

/** For the header badge: alerts nobody has acknowledged, how many of them are late and how many Class I. */
final case class AlertCount(open: Int, overdue: Int, classOne: Int) derives Codec.AsObject

/** A step sent by the browser: `acknowledge`, `assign` (with `assignee`) or `note`. */
final case class AlertStep(step: String, note: Option[String], assignee: Option[String], user: Option[String])
    derives Codec.AsObject

final case class BulkRequest(ids: List[String], note: Option[String], user: Option[String])
    derives Codec.AsObject

final case class BulkResult(acknowledged: Int, skipped: Int) derives Codec.AsObject

/** An address without its secret part. */
final case class MaskedUrl(host: String, last4: String) derives Codec.AsObject

final case class SettingsView(
    webhook: Option[MaskedUrl],
    kind: String,
    escalation: Option[MaskedUrl],
    dueClassI: Int,
    dueClassII: Int,
    dueClassIII: Int,
    minimumClass: String,
    publicUrl: Option[String]
) derives Codec.AsObject

/** An address left out is kept; an empty one is removed. */
final case class SettingsRequest(
    webhookUrl: Option[String],
    kind: String,
    escalationUrl: Option[String],
    dueClassI: Int,
    dueClassII: Int,
    dueClassIII: Int,
    minimumClass: String,
    user: Option[String]
) derives Codec.AsObject

final case class TestRequest(target: String) derives Codec.AsObject

final case class TestResult(ok: Boolean, message: String) derives Codec.AsObject

/** `GET /api/alerts?state=open|all`, `GET /api/alerts/count`, `POST /api/alerts/{id}/steps`, `POST
  * /api/alerts/acknowledge`, and for admins `/api/alert-settings` (who may pass is decided by
  * `Auth.protect`).
  */
object AlertRoutes extends RouteGroup:

  val MaxNote: Int = 1000
  val MaxName: Int = 120
  val MaxBulk: Int = 1000

  private val log = LoggerFactory.getLogger(getClass)

  val ensureTables: ConnectionIO[Unit] = AlertStore.ensureTables

  def mask(url: String): MaskedUrl =
    MaskedUrl(Try(Option(new URI(url).getHost)).toOption.flatten.getOrElse("?"), url.takeRight(4))

  private def view(a: Alert, events: List[AlertEvent], now: LocalDateTime): AlertView =
    val ack = events.find(_.step == "acknowledged")
    val link = a.kind match
      case "recall"  => a.recallNumber.map(n => s"case.html?recall=${java.net.URLEncoder.encode(n, "UTF-8")}")
      case "backlog" => Some("recalls.html")
      case _         => Some(a.objectKey).filter(_.startsWith("https://"))
    AlertView(
      a.alertId,
      a.kind,
      a.recallNumber,
      a.classification,
      a.answer,
      a.title,
      a.detail,
      a.raisedAt.toString,
      a.dueAt.toString,
      AlertRules.state(events.map(_.step), a.dueAt, now),
      ack.map(_.user),
      ack.map(_.at),
      events.reverse.find(_.step == "assigned").flatMap(_.note).map(_.takeWhile(_ != '\n')),
      link,
      events
    )

  /** Most urgent first: late ones by class, then by due time, then acknowledged, then resolved. */
  private def urgency(v: AlertView): (Int, Int, String) =
    val group = List(AlertRules.Overdue, AlertRules.Open, AlertRules.Acknowledged).indexOf(v.state) match
      case -1 => 3
      case i  => i
    (group, if group == 0 then AlertRules.rank(v.classification) else 0, v.dueAt)

  private def views(now: LocalDateTime): ConnectionIO[List[AlertView]] =
    (AlertStore.alerts, AlertStore.events).mapN { (alerts, events) =>
      alerts.map(a => view(a, events.getOrElse(a.alertId, Nil), now)).sortBy(urgency)
    }

  def count(alerts: List[AlertView]): AlertCount =
    val waiting = alerts.filter(a => a.state == AlertRules.Open || a.state == AlertRules.Overdue)
    AlertCount(
      waiting.size,
      waiting.count(_.state == AlertRules.Overdue),
      waiting.count(a => AlertRules.rank(a.classification) == 1)
    )

  private def clean(text: Option[String]): Option[String] = text.map(_.trim).filter(_.nonEmpty)

  private def bad(message: String): IO[Response[IO]] = Respond.error(Status.BadRequest, message)

  private def conflict(message: String): ConnectionIO[IO[Response[IO]]] =
    Respond.error(Status.Conflict, message).pure[ConnectionIO]

  private def guarded(response: IO[Response[IO]]): IO[Response[IO]] =
    response.handleErrorWith { e =>
      IO(log.error(s"database error: ${e.getClass.getSimpleName}")) *>
        Respond.error(Status.InternalServerError, "internal error")
    }

  /** The name to record, and refusals common to every step. */
  private def named(request: Request[IO], typed: Option[String], note: Option[String])(
      then_ : String => IO[Response[IO]]
  ): IO[Response[IO]] =
    val user = Identity.name(request, typed.getOrElse("")).trim
    if user.isEmpty then bad("enter your name: it is recorded with each step")
    else if note.exists(_.length > MaxNote) then bad(s"the note is longer than $MaxNote characters")
    else then_(user)

  private def step(
      xa: Transactor[IO],
      id: String,
      body: AlertStep,
      user: String,
      now: LocalDateTime
  ): IO[Response[IO]] =
    val note = clean(body.note)
    val assignee = clean(body.assignee)
    def save(stored: String, text: Option[String], alert: Alert): ConnectionIO[IO[Response[IO]]] =
      AlertStore.record(id, stored, user, text, now) *>
        AlertStore.eventsOf(id).map(events => Respond.json(Status.Created, view(alert, events, now)))
    guarded(
      AlertStore
        .one(id)
        .flatMap {
          case None        => Respond.error(Status.NotFound, "no such alert").pure[ConnectionIO]
          case Some(alert) =>
            AlertStore.eventsOf(id).flatMap { events =>
              val resolved = events.exists(_.step == "resolved")
              body.step match
                case "note" =>
                  note.fold(bad("write the note first").pure[ConnectionIO])(n => save("note", Some(n), alert))
                case "acknowledge" | "assign" if resolved => conflict("this alert is already resolved")
                case "acknowledge"                        =>
                  events.find(_.step == "acknowledged") match
                    case Some(e) => conflict(s"already acknowledged by ${e.user}")
                    case None    => save("acknowledged", note, alert)
                case "assign" =>
                  assignee.filter(_.length <= MaxName).map(_.replaceAll("\\s+", " ")) match
                    case None =>
                      bad(s"say who to assign it to, in $MaxName characters or less").pure[ConnectionIO]
                    // the first line is the name, what follows is the note
                    case Some(a) => save("assigned", Some((a :: note.toList).mkString("\n")), alert)
                case _ => bad("step must be acknowledge, assign or note").pure[ConnectionIO]
            }
        }
        .transact(xa)
        .flatten
    )

  private def bulk(
      xa: Transactor[IO],
      body: BulkRequest,
      user: String,
      now: LocalDateTime
  ): IO[Response[IO]] =
    val ids = body.ids.distinct
    guarded(
      views(now)
        .flatMap { all =>
          val waiting = all
            .filter(a => a.state == AlertRules.Open || a.state == AlertRules.Overdue)
            .map(_.alertId)
            .toSet
          val chosen = ids.filter(waiting.contains)
          chosen
            .traverse_(AlertStore.record(_, "acknowledged", user, clean(body.note), now))
            .as(BulkResult(chosen.size, ids.size - chosen.size))
        }
        .transact(xa)
        .flatMap(Respond.json(Status.Ok, _))
    )

  private def settingsView(s: Settings, base: Option[String]): SettingsView =
    SettingsView(
      s.webhookUrl.map(mask),
      s.kind,
      s.escalationUrl.map(mask),
      s.due.classI,
      s.due.classII,
      s.due.classIII,
      s.minimumClass,
      base
    )

  private val Classes = List("Class I", "Class II", "Class III")

  private def refusal(r: SettingsRequest): Option[String] =
    if !Payloads.Kinds.contains(r.kind) then Some(s"kind must be one of ${Payloads.Kinds.mkString(", ")}")
    else if !List(r.dueClassI, r.dueClassII, r.dueClassIII).forall(h => h >= 1 && h <= 720) then
      Some("due hours must be from 1 to 720")
    else if !Classes.contains(r.minimumClass) then
      Some(s"minimumClass must be one of ${Classes.mkString(", ")}")
    else None

  private def saveSettings(
      xa: Transactor[IO],
      sender: Sender,
      r: SettingsRequest,
      user: String,
      now: LocalDateTime,
      base: Option[String]
  ): IO[Response[IO]] =
    val sent =
      List("the webhook address" -> clean(r.webhookUrl), "the escalation address" -> clean(r.escalationUrl))
    refusal(r).fold(
      sent
        .traverse((label, url) =>
          url.traverse(sender.check).map(_.flatMap(_.left.toOption).map(w => s"$label: $w"))
        )
        .map(_.flatten.headOption)
        .flatMap {
          case Some(why) => bad(why)
          case None      =>
            guarded(
              AlertStore.settings
                .flatMap { old =>
                  def merge(given_ : Option[String], kept: Option[String]) =
                    given_.fold(kept)(u => clean(Some(u)))
                  val webhook = merge(r.webhookUrl, old.webhookUrl)
                  val escalation = merge(r.escalationUrl, old.escalationUrl)
                  val next = Settings(
                    webhook,
                    r.kind,
                    escalation,
                    DueHours(r.dueClassI, r.dueClassII, r.dueClassIII),
                    r.minimumClass,
                    Option.when(webhook.isDefined || escalation.isDefined)(old.since.getOrElse(now))
                  )
                  AlertStore.save(next, user, now).as(next)
                }
                .transact(xa)
                .flatMap(s => Respond.json(Status.Ok, settingsView(s, base)))
            )
        }
    )(bad)

  private def test(
      xa: Transactor[IO],
      sender: Sender,
      target: String,
      base: Option[String]
  ): IO[Response[IO]] =
    guarded(AlertStore.settings.transact(xa).flatMap { s =>
      val url = if target == "escalation" then s.escalationUrl else s.webhookUrl
      url.fold(Respond.json(Status.Ok, TestResult(false, "No address is saved for this yet."))) { to =>
        val body = Payloads.body(
          s.kind,
          "MedSignal: test message. No action needed." + base.fold("")(b => s" $b/alerts.html"),
          escalation = false,
          Nil
        )
        sender
          .send(to, body)
          .flatMap(result =>
            Respond.json(
              Status.Ok,
              result.fold(
                why => TestResult(false, s"Not sent: $why."),
                _ => TestResult(true, "Sent. Check that it arrived in the channel.")
              )
            )
          )
      }
    })

  def routes(xa: Transactor[IO]): HttpRoutes[IO] =
    routes(xa, Clock.systemUTC(), new Sender(), AlertJob.publicUrl)

  def routes(xa: Transactor[IO], clock: Clock, sender: Sender, base: Option[String]): HttpRoutes[IO] =
    def now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS)
    HttpRoutes.of[IO] {
      case request @ GET -> Root / "api" / "alerts" =>
        val all = request.params.get("state").contains("all")
        guarded(
          views(now)
            .map(v => if all then v else v.filter(_.state != AlertRules.Resolved))
            .transact(xa)
            .flatMap(Respond.json(Status.Ok, _))
        )
      case GET -> Root / "api" / "alerts" / "count" =>
        guarded(views(now).map(count).transact(xa).flatMap(Respond.json(Status.Ok, _)))
      case request @ POST -> Root / "api" / "alerts" / "acknowledge" =>
        request.attemptAs[BulkRequest].value.flatMap {
          case Left(_)                                => bad("body must be {ids, note, user}")
          case Right(body) if body.ids.size > MaxBulk => bad(s"at most $MaxBulk alerts at once")
          case Right(body) => named(request, body.user, body.note)(bulk(xa, body, _, now))
        }
      case request @ POST -> Root / "api" / "alerts" / id / "steps" =>
        request.attemptAs[AlertStep].value.flatMap {
          case Left(_)     => bad("body must be {step, note, assignee, user}")
          case Right(body) => named(request, body.user, body.note)(step(xa, id, body, _, now))
        }
      case GET -> Root / "api" / "alert-settings" =>
        guarded(
          AlertStore.settings.transact(xa).flatMap(s => Respond.json(Status.Ok, settingsView(s, base)))
        )
      case request @ POST -> Root / "api" / "alert-settings" =>
        request.attemptAs[SettingsRequest].value.flatMap {
          case Left(_)  => bad("body must be the settings")
          case Right(r) =>
            named(request, r.user, None)(saveSettings(xa, sender, r, _, now, base))
        }
      case request @ POST -> Root / "api" / "alert-settings" / "test" =>
        request.attemptAs[TestRequest].value.flatMap {
          case Left(_)  => bad("body must be {target}")
          case Right(r) => test(xa, sender, r.target, base)
        }
    }
