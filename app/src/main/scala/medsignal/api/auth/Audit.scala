package medsignal.api.auth

import java.time.{Clock, LocalDateTime}

import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.Codec

/** One line of the record of who did what to accounts and access. `at` is UTC. */
final case class AuditEvent(
    at: String,
    action: String,
    actor: Option[String],
    subject: Option[String],
    detail: Option[String]
) derives Codec.AsObject

/** The `audit_event` table. It only grows: nothing updates or deletes a row. */
object Audit:

  /** Adds a line, in the caller's transaction. Never put a password, a token or patient data in it. */
  def record(
      action: String,
      actor: Option[Identity],
      subject: Option[String] = None,
      detail: Option[String] = None,
      clock: Clock = Clock.systemUTC()
  ): ConnectionIO[Unit] =
    FC.delay(LocalDateTime.now(clock)).flatMap { at =>
      sql"""INSERT INTO audit_event (happened_at, action, actor, actor_id, subject, detail)
            VALUES ($at, $action, ${actor.map(_.name)}, ${actor.map(_.userId)}, ${subject.map(_.take(300))},
                    ${detail.map(_.take(300))})""".update.run.map(_ => ())
    }

  /** The newest lines first. */
  def recent(limit: Int): ConnectionIO[List[AuditEvent]] =
    sql"""SELECT happened_at, action, actor, subject, detail FROM audit_event
          ORDER BY event_no DESC LIMIT $limit"""
      .query[(LocalDateTime, String, Option[String], Option[String], Option[String])]
      .map((at, action, actor, subject, detail) => AuditEvent(at.toString, action, actor, subject, detail))
      .to[List]
