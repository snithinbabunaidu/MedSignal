package medsignal.api.feed

import java.sql.Timestamp
import java.time.{Clock, LocalDateTime}

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import medsignal.api.jobs.Job

/** Keeps the drug items of FDA's recall announcements in `early_notice`. The feed holds only the newest
  * items, so what was seen before is kept.
  */
final class EarlyFeed(web: Web, clock: Clock):

  private def fail[A](message: String): IO[A] = IO.raiseError(new RuntimeException(message))

  /** True when the item was not held before. `first_seen_at` stays. */
  private def store(a: Announcement, now: Timestamp): ConnectionIO[Boolean] =
    val at = Timestamp.valueOf(a.publishedAt)
    sql"""UPDATE early_notice SET title = ${a.title}, company = ${a.company}, product = ${a.product},
            published_at = $at, summary = ${a.summary} WHERE link = ${a.link}""".update.run.flatMap {
      case 0 =>
        sql"""INSERT INTO early_notice (link, title, company, product, published_at, summary, first_seen_at)
              VALUES (${a.link}, ${a.title}, ${a.company}, ${a.product}, $at, ${a.summary}, $now)""".update.run
          .as(true)
      case _ => false.pure[ConnectionIO]
    }

  def run(xa: Transactor[IO]): IO[String] =
    for
      _ <- FeedStore.ensureTables.transact(xa)
      reply <- web.get(EarlyNotices.Url)
      _ <- fail(s"FDA feed: HTTP ${reply.status}").unlessA(reply.status == 200)
      items <- EarlyNotices.parse(reply.body).fold(fail, IO.pure)
      drugs = items.filter(a => EarlyNotices.isDrug(a.title, a.summary.getOrElse(""))).distinctBy(_.link)
      now = Timestamp.valueOf(LocalDateTime.now(clock))
      added <- drugs.traverse(store(_, now)).transact(xa)
    yield s"${items.size} items in the FDA feed, ${drugs.size} about drugs or unsure, " +
      s"${added.count(identity)} new"

object EarlyNoticeJob extends Job:

  val name: String = "early-notices"

  val every: FiniteDuration = 1.hour

  def run(xa: Transactor[IO]): IO[String] = new EarlyFeed(Web.live, Clock.systemUTC()).run(xa)
