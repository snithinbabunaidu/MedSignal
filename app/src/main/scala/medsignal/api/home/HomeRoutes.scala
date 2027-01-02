package medsignal.api.home

import java.sql.Timestamp
import java.time.{Clock, LocalDate, LocalDateTime}
import java.time.format.DateTimeFormatter

import scala.util.Try

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import medsignal.api.{Database, Respond, RouteGroup, SignalRow}
import medsignal.api.ai.{AiRules, AiStore}
import medsignal.api.alerts.{AlertJob, Decisions}
import medsignal.api.changes.ChangesRoutes
import medsignal.api.feed.{RecallFeedJob, Staleness}
import medsignal.api.purchases.{Concern, SiteImpact}
import medsignal.api.recall.{CaseEvent, CaseRules}
import medsignal.api.signalfile.SignalFileLoads
import medsignal.api.signals.{OurDrugs, SignalsRoutes}
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** `GET /api/home`: everything the home page shows, in one request. The tables of other parts may be missing,
  * so each section is read on its own and left out when it cannot be read.
  */
object HomeRoutes extends RouteGroup:

  private val log = LoggerFactory.getLogger(getClass)

  val ensureTables: ConnectionIO[Unit] = doobie.FC.unit

  private def section[A](xa: Transactor[IO], tables: String*)(query: ConnectionIO[A]): IO[Option[A]] =
    Database
      .tablesExist(tables*)
      .flatMap(ok => if ok then query.map(Option(_)) else Option.empty[A].pure[ConnectionIO])
      .transact(xa)
      .handleErrorWith(e => IO(log.error(s"home: could not read ${tables.mkString(", ")}", e)).as(None))

  private def count(query: Fragment): ConnectionIO[Int] = query.query[Int].unique

  private def any(table: Fragment): ConnectionIO[Boolean] =
    count(fr"SELECT COUNT(*) FROM" ++ table).map(_ > 0)

  private val cases: ConnectionIO[Map[String, List[CaseEvent]]] =
    Database.tablesExist("recall_case_event").flatMap {
      case false => Map.empty[String, List[CaseEvent]].pure[ConnectionIO]
      case true  =>
        sql"""SELECT recall_number, step, assessment, note, user_name, recorded_at
              FROM recall_case_event ORDER BY event_no"""
          .query[(String, String, Option[String], Option[String], String, Timestamp)]
          .to[List]
          .map(_.groupMap(_._1)(r => CaseEvent(r._2, r._3, r._4, r._5, r._6.toLocalDateTime.toString)))
    }

  /** As the alerts part counts them: waiting means neither acknowledged nor resolved. */
  private def alerts(now: Timestamp): ConnectionIO[AlertFigures] =
    val waiting = fr"""FROM alert a WHERE NOT EXISTS (SELECT 1 FROM alert_event e
      WHERE e.alert_id = a.alert_id AND e.step IN ('acknowledged', 'resolved'))"""
    (
      count(fr"SELECT COUNT(*)" ++ waiting),
      count(fr"SELECT COUNT(*)" ++ waiting ++ fr"AND a.due_at <= $now")
    ).mapN(AlertFigures.apply)

  /** The newest request of each unit for a recall says where the unit stands, as the pulls part reads it. */
  private def pulls(now: Timestamp): ConnectionIO[PullFigures] =
    val waiting = fr"""FROM pull_task t
      WHERE t.task_id IN (SELECT MAX(task_id) FROM pull_task GROUP BY recall_number, unit_id)
      AND NOT EXISTS (SELECT 1 FROM pull_event e
        WHERE e.task_id = t.task_id AND e.step IN ('confirmed', 'cancelled'))"""
    (
      count(fr"SELECT COUNT(*)" ++ waiting),
      count(fr"SELECT COUNT(*)" ++ waiting ++ fr"AND t.due_at < $now"),
      count(fr"SELECT COUNT(DISTINCT t.unit_id)" ++ waiting)
    ).mapN(PullFigures.apply)

  private def newestReport: ConnectionIO[Option[LocalDate]] =
    sql"SELECT MAX(report_date) FROM recall_notice".query[Option[LocalDate]].unique

  private val lastSuccess: ConnectionIO[Option[Timestamp]] =
    sql"SELECT MAX(ran_at) FROM job_run WHERE ok AND name = ${RecallFeedJob.name}"
      .query[Option[Timestamp]]
      .unique

  /** Notices by when they were published (`seen` false) or first seen by this installation. */
  private def notices(since: Timestamp, seen: Boolean = false): ConnectionIO[NoticeFigures] =
    val day = if seen then fr"first_seen_at" else fr"COALESCE(published_at, first_seen_at)"
    val recent = fr"FROM early_notice WHERE" ++ day ++ fr">= $since"
    (
      count(fr"SELECT COUNT(*)" ++ recent),
      (fr"SELECT title, company, link, published_at" ++ recent ++
        fr"ORDER BY" ++ day ++ fr"DESC LIMIT 3")
        .query[(String, Option[String], String, Option[Timestamp])]
        .map((title, company, link, at) =>
          NoticeHead(title, company, link, at.map(_.toLocalDateTime.toString))
        )
        .to[List]
    ).mapN(NoticeFigures.apply)

  /** Drugs of the formulary with a current shortage; none until the shortage list has been loaded. */
  private val shortages: ConnectionIO[Option[Int]] =
    count(sql"SELECT COUNT(*) FROM shortage_load").flatMap {
      case 0 => Option.empty[Int].pure[ConnectionIO]
      case _ =>
        (
          sql"SELECT generic_name, ndc9 FROM shortage WHERE is_current AND status = 'Current'"
            .query[(String, Option[String])]
            .to[List],
          sql"SELECT name, ndc FROM site_formulary".query[(Option[String], Option[String])].to[List]
        ).mapN((listed, formulary) => Some(HomeRules.shortages(listed, formulary)))
    }

  /** The signal figures last read, with what they were read from. */
  private type Kept = Ref[IO, Option[(String, SignalFigures)]]

  /** The answers recorded about the AI's findings; they only grow, so the count tells a new one. */
  private val aiAnswers: ConnectionIO[(Int, Option[Timestamp])] =
    Database.tablesExist("ai_review_event").flatMap {
      case false => (0, Option.empty[Timestamp]).pure[ConnectionIO]
      case true  =>
        sql"SELECT COUNT(*), MAX(decided_at) FROM ai_review_event".query[(Int, Option[Timestamp])].unique
    }

  /** The uploads of the site's drug list, which only grow in number. */
  private val formularyVersion: ConnectionIO[Int] =
    Database.tablesExist("site_upload").flatMap {
      case false => 0.pure[ConnectionIO]
      case true  => count(fr"SELECT COUNT(*) FROM site_upload")
    }

  /** What the signal figures depend on: the publishes, the site's drug list, and the decisions made since, on
    * signals and on the AI's findings. None where publishes are not recorded, and then nothing is kept.
    */
  private val signalsVersion: ConnectionIO[Option[String]] =
    Database.tablesExist("publish_state", "triage_event").flatMap {
      case false => Option.empty[String].pure[ConnectionIO]
      case true  =>
        (
          sql"SELECT table_name, published_at FROM publish_state ORDER BY table_name"
            .query[(String, Option[Timestamp])]
            .to[List],
          sql"SELECT COUNT(*), MAX(decided_at) FROM triage_event".query[(Int, Option[Timestamp])].unique,
          aiAnswers,
          formularyVersion
        ).mapN((publishes, decisions, answers, list) => Some(s"$publishes $decisions $answers $list"))
    }

  /** Counting the queue reads every signal, so the figures are kept until a publish or a decision. */
  private def keptSignals(xa: Transactor[IO], kept: Kept): IO[Option[SignalFigures]] =
    section(xa)(signalsVersion).map(_.flatten).flatMap {
      case None          => signals(xa)
      case Some(version) =>
        kept.get.flatMap {
          case Some((`version`, figures)) => IO.pure(Some(figures))
          case _                          =>
            // figures with an unread AI reading are not kept, so that the next request tries again
            signals(xa).flatTap(
              _.filter(_.ai.forall(_.read)).traverse_(figures => kept.set(Some(version -> figures)))
            )
        }
    }

  /** What the AI reading says of the review queue: the mark of each signal where it differs from the rules,
    * how many of the queue's reactions not on the label it found there and nobody has checked, and whether it
    * has read every label in full.
    */
  private final case class AiQueue(
      marks: Map[(String, String), String],
      unchecked: Long,
      everyLabel: Boolean
  )

  private def aiQueue(ours: Option[List[String]]): ConnectionIO[AiQueue] =
    (
      AiStore.differingFindings,
      AiStore.allDecisions,
      SignalsRoutes.pairs(Some("unlabeled"), AiStore.differsOnSignal, ours),
      AiStore.labelReads
    ).mapN { (findings, decisions, queue, reads) =>
      val history = decisions.groupBy(d => (d.rxcui, d.term))
      val marked = findings.flatMap { f =>
        val pair = (f.rxcui, f.term)
        AiRules.mark(f, history.getOrElse(pair, Nil)).map(mark => (pair, mark, AiRules.saysOnLabel(f)))
      }
      val onLabel = marked.collect { case (pair, AiRules.Waiting, true) => pair }.toSet
      val summary = AiRules.summary(reads)
      AiQueue(
        marked.map((pair, mark, _) => pair -> mark).toMap,
        queue.count(onLabel).toLong,
        summary.full == summary.labels
      )
    }

  /** None while no AI reading is published, `Some(None)` when it cannot be read. */
  private def ai(xa: Transactor[IO], ours: Option[List[String]]): IO[Option[Option[AiQueue]]] =
    section(xa)(AiStore.published).flatMap {
      case None        => IO.pure(Some(None))
      case Some(false) => IO.pure(None)
      case Some(true)  => section(xa)(aiQueue(ours)).map(Some(_))
    }

  /** The top of the review queue as `GET /api/signals` lists it, limited to reactions not on the label. The
    * queries are read side by side: each takes a connection, and none waits for another. The AI reading adds
    * marks and a line; it moves and hides nothing.
    */
  private def signals(xa: Transactor[IO]): IO[Option[SignalFigures]] =
    val notPublished = SignalFigures(false, 0, Nil, false, 0, None)
    val loaded = Database
      .tablesExist(SignalsRoutes.Tables*)
      .flatMap(ok => if ok then any(fr"signal") else false.pure[ConnectionIO])
    section(xa)(loaded).flatMap {
      case None        => IO.pure(None)
      case Some(false) => IO.pure(Some(notPublished))
      case Some(true)  => section(xa)(OurDrugs.read).flatMap(_.flatTraverse(figures(xa, _)))
    }

  /** The figures of the site's own drugs; of every drug where the site has uploaded no list. */
  private def figures(xa: Transactor[IO], list: Option[OurDrugs]): IO[Option[SignalFigures]] =
    val unlabeled = Some("unlabeled")
    val ours = list.map(_.drugs)
    (
      section(xa)(SignalsRoutes.count(None, None, unlabeled, drugs = ours)),
      section(xa)(SignalsRoutes.query(None, None, unlabeled, HomeRules.Shown, drugs = ours)),
      section(xa)(
        sql"SELECT DISTINCT rxcui FROM signal WHERE labeled_status = 'no_label'"
          .query[String]
          .to[List]
          .map(_.count(d => ours.forall(_.contains(d))))
      ),
      section(xa, "publish_state")(
        sql"SELECT MAX(published_at) FROM publish_state WHERE table_name = 'signal'"
          .query[Option[Timestamp]]
          .unique
      ),
      section(xa)(
        sql"SELECT 1 FROM signal WHERE labeled_status <> 'no_label' LIMIT 1".query[Int].option
      ),
      ai(xa, ours),
      section(xa, "adverse_event_stat")(
        sql"SELECT MAX(quarter) FROM adverse_event_stat".query[Option[String]].unique
      )
    ).parMapN { (total, rows, unread, published, compared, reading, quarter) =>
      (total, rows, unread, compared).mapN { (n, top, without, read) =>
        val marks = reading.flatten.fold(Map.empty[(String, String), String])(_.marks)
        SignalFigures(
          true,
          n,
          top.map(row => head(row, marks.get((row.signal.rxcui, row.signal.term)))),
          read.isDefined,
          without,
          published.flatten.map(_.toLocalDateTime.toLocalDate.toString),
          // with nothing counted there is nothing for the AI to add to
          reading
            .filter(_ => n > 0 && read.isDefined)
            .map(queue => HomeRules.aiDoubts(queue.map(q => (q.unchecked, q.everyLabel)))),
          quarter.flatten,
          false,
          list.map(HomeRules.listed)
        )
      }
    }

  private def head(row: SignalRow, mark: Option[String]): SignalHead =
    val s = row.signal
    SignalHead(
      s.rxcui,
      row.drugName,
      s.term,
      HomeRules.reaction(s.term),
      s.a,
      s.seriousShare.map(share => math.round(share * s.a)),
      s.tier,
      HomeRules.why(s.tier),
      s.triageStatus,
      mark,
      s.closeOnLabel
    )

  /** The days of the change stage's newest runs; a run id starts with its day. */
  private val changeRuns: ConnectionIO[List[LocalDate]] =
    Database.tablesExist("run_metrics").flatMap {
      case false => List.empty[LocalDate].pure[ConnectionIO]
      case true  =>
        sql"""SELECT DISTINCT SUBSTRING(run_id, 1, 8) FROM run_metrics WHERE stage = 'changes.events'
              ORDER BY 1 DESC LIMIT 2"""
          .query[String]
          .to[List]
          .map(_.flatMap(d => Try(LocalDate.parse(d, DateTimeFormatter.BASIC_ISO_DATE)).toOption))
    }

  private val drugNames: ConnectionIO[Map[String, String]] =
    Database.tablesExist("drug").flatMap {
      case false => Map.empty[String, String].pure[ConnectionIO]
      case true  => sql"SELECT rxcui, name FROM drug".query[(String, String)].to[List].map(_.toMap)
    }

  private def changes(yesterday: LocalDate): ConnectionIO[DataChanges] =
    Database.tablesExist("change_event").flatMap {
      case false => HomeRules.NoChangeRecord.pure[ConnectionIO]
      case true  =>
        (ChangesRoutes.latest, changeRuns, drugNames).mapN(HomeRules.dataChanges(_, _, _, yesterday))
    }

  /** Recall alerts raised since `since`, the most serious first. The grouped alert about older recalls, which
    * the first run raises, is not news.
    */
  private def recallNews(since: Timestamp): ConnectionIO[RecallNews] =
    val recent = fr"FROM alert WHERE kind = 'recall' AND raised_at >= $since AND recall_number IS NOT NULL"
    (
      count(fr"SELECT COUNT(*)" ++ recent),
      (fr"SELECT recall_number, classification, title, answer, object_key, detail" ++ recent ++
        // "Class I" is the shortest name, so the most serious sorts first
        fr"ORDER BY LENGTH(classification), raised_at DESC, recall_number LIMIT ${HomeRules.Shown}")
        .query[(String, String, String, Option[String], String, String)]
        .map((number, cls, title, answer, key, detail) =>
          RecallChange(number, cls, HomeRules.shortened(title), answer, HomeRules.what(key, detail))
        )
        .to[List],
      Database.tablesExist("job_run").flatMap {
        case false => Option.empty[Timestamp].pure[ConnectionIO]
        case true  =>
          sql"SELECT MAX(ran_at) FROM job_run WHERE ok AND name = ${AlertJob.name}"
            .query[Option[Timestamp]]
            .unique
      }
    ).mapN((n, items, checked) => RecallNews(n, items, checked.map(_.toLocalDateTime.toString)))

  private def page(
      xa: Transactor[IO],
      clock: Clock,
      impact: ConnectionIO[List[Concern]],
      kept: Kept
  ): IO[HomePage] =
    // the signals are read while the rest is, so that the page is no slower for them
    (rest(xa, clock, impact), keptSignals(xa, kept)).parMapN { (page, read) =>
      val today = LocalDate.now(clock)
      val figures = read.map(f => f.copy(outdated = HomeRules.outdated(f.newestQuarter, today)))
      page.copy(
        signals = figures,
        signalsPublished = figures.exists(_.published),
        answers = page.answers.copy(signals = HomeRules.signalsAnswer(figures))
      )
    }

  private def rest(xa: Transactor[IO], clock: Clock, impact: ConnectionIO[List[Concern]]): IO[HomePage] =
    val now = LocalDateTime.now(clock)
    val at = Timestamp.valueOf(now)
    for
      recalls <- section(xa, "recall_notice", "recall_code")(
        (impact, cases).tupled.flatMap { (concerns, known) =>
          Decisions.fresh(concerns.map(_.recall)).map(HomeRules.recalls(concerns, known, _))
        }
      )
      alertFigures <- section(xa, "alert", "alert_event")(alerts(at))
      pullFigures <- section(xa, "pull_task", "pull_event")(pulls(at))
      openCases <- section(xa, "recall_case_event")(
        cases.map(_.values.count(events => !CaseRules.closed(events)))
      )
      report <- section(xa, "recall_notice")(newestReport)
      success <- section(xa, "job_run")(lastSuccess)
      early <- section(xa, "early_notice")(notices(Timestamp.valueOf(now.minusDays(7))))
      short <- section(xa, "shortage", "shortage_load", "site_formulary")(shortages)
      since = now.minusHours(24)
      load <- section(xa)(SignalFileLoads.last)
      data <- section(xa)(changes(since.toLocalDate)).map(_.map(HomeRules.withFile(_, load.flatten)))
      news <- section(xa, "alert")(recallNews(Timestamp.valueOf(since)))
      newNotices <- section(xa, "early_notice")(notices(Timestamp.valueOf(since), seen = true))
      users <- section(xa, "app_user")(count(sql"SELECT COUNT(*) FROM app_user").map(_ > 1))
      formulary <- section(xa, "site_formulary")(any(fr"site_formulary"))
      purchases <- section(xa, "purchase")(any(fr"purchase"))
      units <- section(xa, "unit")(any(fr"unit"))
      checked <- section(xa, "check_event")(any(fr"check_event"))
    yield
      val newest = report.flatten
      val succeeded = success.flatten.map(_.toLocalDateTime)
      val current = Staleness.of(newest, succeeded, now)
      HomePage(
        now.withNano(0).toString,
        recalls,
        alertFigures,
        pullFigures,
        openCases,
        Freshness(newest, succeeded.map(_.toString), current.stale, current.sourceQuiet),
        early,
        short.flatten,
        false,
        Setup(users, formulary, purchases, units, checked),
        None,
        data,
        news,
        newNotices,
        since.withNano(0).toString,
        Answers(
          "",
          HomeRules.recallsAnswer(
            recalls,
            formulary.contains(true) || purchases.contains(true),
            newest,
            current.stale
          ),
          HomeRules.changesAnswer(
            since,
            data,
            news,
            newNotices,
            current.stale,
            load.flatten.exists(!_.loadedAt.isBefore(since))
          )
        )
      )

  def routes(xa: Transactor[IO]): HttpRoutes[IO] =
    val clock = Clock.systemUTC()
    // the date is read on every request
    routes(xa, clock, doobie.FC.delay(LocalDate.now(clock)).flatMap(SiteImpact.concerns(_)))

  def routes(xa: Transactor[IO], clock: Clock, impact: ConnectionIO[List[Concern]]): HttpRoutes[IO] =
    val kept: Kept = Ref.unsafe[IO, Option[(String, SignalFigures)]](None)
    HttpRoutes.of[IO] { case GET -> Root / "api" / "home" =>
      page(xa, clock, impact, kept).flatMap(Respond.json(Status.Ok, _))
    }
