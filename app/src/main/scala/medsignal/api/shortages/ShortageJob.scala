package medsignal.api.shortages

import java.sql.Timestamp
import java.time.{Clock, LocalDateTime}

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import medsignal.api.jobs.Job

/** Loads openFDA drug shortages into `shortage`. Only a load that has every record changes the table: after a
  * partial answer nothing is written, so nothing looks ended that may not be.
  */
object ShortageJob extends Job:

  val name: String = "shortages"

  val every: FiniteDuration = 12.hours

  private val Path = "/drug/shortages.json"
  private val PageSize = 1000

  /** openFDA allows 240 requests a minute without a key. */
  private val Between = 300.millis

  val ensureTables: ConnectionIO[Unit] =
    List(
      sql"""CREATE TABLE IF NOT EXISTS shortage (
              shortage_id VARCHAR PRIMARY KEY, generic_name VARCHAR NOT NULL, company VARCHAR,
              presentation VARCHAR, ndc VARCHAR, ndc9 VARCHAR, status VARCHAR NOT NULL, availability VARCHAR,
              reason VARCHAR, dosage_form VARCHAR, related_info VARCHAR, initial_date DATE, update_date DATE,
              discontinued_date DATE, first_seen_at TIMESTAMP NOT NULL, last_seen_at TIMESTAMP NOT NULL,
              is_current BOOLEAN NOT NULL)""",
      sql"CREATE INDEX IF NOT EXISTS shortage_ndc9 ON shortage(ndc9)",
      sql"""CREATE TABLE IF NOT EXISTS shortage_load (
              loaded_at TIMESTAMP NOT NULL, records INT NOT NULL, source_updated VARCHAR)"""
    ).traverse_(_.update.run)

  private def fail[A](why: String): IO[A] =
    IO.raiseError(new RuntimeException(s"shortages not loaded, the list in use is unchanged: $why"))

  private def page(openFda: OpenFda, skip: Int, pause: FiniteDuration): IO[ShortagePage] =
    OpenFda
      .retrying(openFda, Path, List("limit" -> PageSize.toString, "skip" -> skip.toString), pause = pause)
      .flatMap { reply =>
        if reply.status != 200 then fail(s"openFDA answered ${reply.status}")
        else ShortageFeed.page(reply.body).fold(fail, IO.pure)
      }

  /** All pages, or a failure: the count must be the total openFDA gives, and it must not move meanwhile. */
  private def download(openFda: OpenFda, pause: FiniteDuration): IO[ShortagePage] =
    page(openFda, 0, pause).flatMap { first =>
      (PageSize until first.total by PageSize).toList
        .traverse(skip => IO.sleep(Between) *> page(openFda, skip, pause))
        .flatMap { rest =>
          val all = first.records ++ rest.flatMap(_.records)
          if first.total == 0 then fail("openFDA returned no records")
          else if rest.exists(p => p.total != first.total || p.updated != first.updated) then
            fail("openFDA's list changed while it was read")
          else if all.size != first.total then fail(s"only ${all.size} of ${first.total} records came")
          else IO.pure(first.copy(records = all))
        }
    }

  private def save(r: ShortageRecord, at: Timestamp): ConnectionIO[Unit] =
    sql"""UPDATE shortage SET status = ${r.status}, availability = ${r.availability}, reason = ${r.reason},
            dosage_form = ${r.dosageForm}, related_info = ${r.relatedInfo}, initial_date = ${r.initialDate},
            update_date = ${r.updateDate}, discontinued_date = ${r.discontinuedDate}, last_seen_at = $at,
            is_current = TRUE WHERE shortage_id = ${r.id}""".update.run.flatMap {
      case 0 =>
        sql"""INSERT INTO shortage (shortage_id, generic_name, company, presentation, ndc, ndc9, status,
                availability, reason, dosage_form, related_info, initial_date, update_date, discontinued_date,
                first_seen_at, last_seen_at, is_current)
              VALUES (${r.id}, ${r.genericName}, ${r.company}, ${r.presentation}, ${r.ndc}, ${r.ndc9},
                ${r.status}, ${r.availability}, ${r.reason}, ${r.dosageForm}, ${r.relatedInfo},
                ${r.initialDate}, ${r.updateDate}, ${r.discontinuedDate}, $at, $at, TRUE)""".update.run.void
      case _ => ().pure[ConnectionIO]
    }

  def load(
      xa: Transactor[IO],
      openFda: OpenFda,
      clock: Clock = Clock.systemUTC(),
      pause: FiniteDuration = 2.seconds
  ): IO[String] =
    download(openFda, pause).flatMap { all =>
      val read = all.records.flatMap(ShortageFeed.record)
      val records = ShortageFeed.merge(read)
      val unread = all.records.size - read.size
      // a few odd records are left out; many mean the format changed, and then nothing is replaced
      if unread * 20 > all.records.size then fail(s"$unread records could not be read")
      else
        val at = Timestamp.valueOf(LocalDateTime.now(clock))
        (ensureTables *>
          sql"UPDATE shortage SET is_current = FALSE WHERE is_current".update.run *>
          records.traverse_(save(_, at)) *>
          sql"""INSERT INTO shortage_load (loaded_at, records, source_updated)
                VALUES ($at, ${records.size}, ${all.updated})""".update.run)
          .transact(xa)
          .as {
            val current = records.count(_.status == ShortageFeed.Current)
            s"${records.size} shortage records loaded, $current current" +
              (if unread > 0 then s", $unread unreadable" else "")
          }
    }

  def run(xa: Transactor[IO]): IO[String] = load(xa, OpenFda.live())
