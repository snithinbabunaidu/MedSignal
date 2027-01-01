package medsignal.api.feed

import java.sql.Timestamp
import java.time.{Clock, LocalDate, LocalDateTime}
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import doobie.Transactor
import doobie.implicits.*
import medsignal.api.jobs.Job

/** Loads openFDA recalls without Spark. The first run loads every recall; a later run loads those reported in
  * the last `RecentDays` days and every recall that is open here or at openFDA, because status and class
  * change later. Nothing is ever deleted, and nothing is written unless every search came back whole.
  */
final class RecallFeed(openFda: OpenFda, clock: Clock):

  val RecentDays = 120

  /** Recall numbers asked for in one search. */
  private val Batch = 100

  /** Recalls written on one connection; each is still committed by itself. */
  private val Chunk = 500

  private def day(d: LocalDate): String = d.format(DateTimeFormatter.BASIC_ISO_DATE)

  /** The records to store, and how many recalls open here openFDA no longer returns. */
  private def changed(xa: Transactor[IO]): IO[(List[RecallRecord], Int)] =
    val today = LocalDate.now(clock)
    for
      recent <- openFda.all(Some(OpenFda.reported(day(today.minusDays(RecentDays)), day(today))))
      ongoing <- openFda.all(Some(OpenFda.Ongoing))
      openHere <- FeedStore.openNumbers.transact(xa)
      seen = (recent ++ ongoing).flatMap(_.recallNumber).map(_.trim).toSet
      missing = openHere.filterNot(seen).sorted
      others <- missing.grouped(Batch).toList.flatTraverse { batch =>
        OpenFda.numbered(batch).fold(IO.pure(List.empty[RecallRecord]))(s => openFda.all(Some(s)))
      }
      found = others.flatMap(_.recallNumber).map(_.trim).toSet
    yield (recent ++ ongoing ++ others, missing.count(n => !found(n)))

  def run(xa: Transactor[IO]): IO[String] =
    for
      _ <- FeedStore.ensureTables.transact(xa)
      loaded <- FeedStore.loaded.transact(xa)
      fetched <- if loaded then changed(xa) else openFda.all(None).map((_, 0))
      (records, gone) = fetched
      _ <- IO.raiseWhen(!loaded && records.isEmpty)(new RuntimeException("openFDA: no recalls at all"))
      // two searches may return the same record
      read = records.distinct.map(FeedRecalls.read)
      recalls = FeedRecalls.latest(read.flatMap(_.toOption))
      skipped = read.flatMap(_.left.toOption)
      changes <- recalls.grouped(Chunk).toList.flatTraverse(FeedStore.upsertEach(_).transact(xa))
      _ <- FeedStore
        .recordLoad(Timestamp.valueOf(LocalDateTime.now(clock)), recalls.size)
        .transact(xa)
        .unlessA(loaded)
    yield
      def count(c: FeedStore.Change) = changes.count(_ == c)
      def skips(s: Skipped) = skipped.count(_ == s)
      val kind = if loaded then "update" else "first load"
      s"$kind: ${recalls.size} recalls read, ${count(FeedStore.Change.Added)} new, " +
        s"${count(FeedStore.Change.Changed)} changed, ${count(FeedStore.Change.Unchanged)} unchanged; " +
        s"skipped ${skips(Skipped.NoNumber)} without a number, ${skips(Skipped.Incomplete)} incomplete, " +
        s"${skips(Skipped.BadDate)} with a bad date" +
        (if gone > 0 then s"; $gone open here are no longer at openFDA and were kept" else "")

object RecallFeedJob extends Job:

  val name: String = "recall-feed"

  val every: FiniteDuration = 6.hours

  private val busy = new AtomicBoolean(false)

  private lazy val feed = new RecallFeed(
    new OpenFda(Web.live, sys.env.get("OPENFDA_API_KEY").map(_.trim).filter(_.nonEmpty)),
    Clock.systemUTC()
  )

  /** One run at a time: a second one waits for the first. */
  def run(xa: Transactor[IO]): IO[String] =
    def claim: IO[Unit] =
      IO(busy.compareAndSet(false, true)).flatMap(ok => if ok then IO.unit else IO.sleep(1.second) *> claim)
    IO.uncancelable(poll => poll(claim) *> poll(feed.run(xa)).guarantee(IO(busy.set(false))))

  def running: Boolean = busy.get()
