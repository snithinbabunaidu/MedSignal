package medsignal.api.alerts

import java.time.temporal.ChronoUnit
import java.time.{Clock, LocalDate, LocalDateTime}

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.impact.Answer
import medsignal.api.jobs.Job
import medsignal.api.purchases.{SiteImpact, SiteRecall}
import medsignal.api.recall.CaseEvent

/** Raises, resolves, escalates and sends alerts. */
object AlertJob extends Job:

  val name: String = "alerts"

  val every: FiniteDuration = 5.minutes

  /** More messages than this in one run go out as one summary. */
  val SummaryOver: Int = 5

  private lazy val sender = new Sender()

  /** The address people reach the app at, for the links in messages. */
  def publicUrl: Option[String] =
    sys.env.get("MEDSIGNAL_PUBLIC_URL").map(_.trim.stripSuffix("/")).filter(_.nonEmpty)

  def run(xa: Transactor[IO]): IO[String] =
    runWith(xa, SiteImpact.open, Clock.systemUTC(), sender, publicUrl)

  /** One run. The site's recalls, the clock and the sender can be replaced. */
  def runWith(
      xa: Transactor[IO],
      source: ConnectionIO[List[SiteRecall]],
      clock: Clock,
      sender: Sender,
      base: Option[String]
  ): IO[String] =
    val now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS)
    val work = source.flatMap { recalls =>
      (
        observe(recalls, now),
        Decisions.carry(None),
        noMatch(recalls, now),
        resolve(now),
        raise(recalls, now)
      ).mapN((_, _, a, b, c) => (c, a + b))
    }
    for
      _ <- AlertStore.ensureTables.transact(xa)
      done <- work.transact(xa)
      escalated <- escalate(now).transact(xa)
      delivered <- deliver(xa, now, sender, base)
      (raised, resolved) = done
      (sent, failed) = delivered
    yield s"$raised raised, $resolved resolved, $escalated escalated, $sent sent, $failed not sent"

  private def clip(text: String, max: Int): String =
    val one = text.replaceAll("\\s+", " ").trim
    if one.length <= max then one else one.take(max - 1).trim + "…"

  private def recallAlert(n: NewAlert, due: DueHours, now: LocalDateTime): Alert =
    val r = n.recall
    val product = r.productText.filter(_.trim.nonEmpty).getOrElse(r.recallNumber)
    val detail = List(n.change, Some(r.why), r.reason.map(x => s"Reason: ${clip(x, 240)}"), r.firm).flatten
      .mkString(" ")
    Alert(
      AlertStore.newId,
      "recall",
      n.key,
      r.classification,
      clip(product, 120),
      detail,
      now,
      now.plusHours(due.of(r.classification)),
      Some(r.recallNumber),
      Some(r.answer.text)
    )

  /** Older recalls as one alert, due as its most serious one. */
  private def backlogAlert(recalls: List[SiteRecall], due: DueHours, now: LocalDateTime): Alert =
    val worst = recalls.minBy(r => AlertRules.rank(r.classification)).classification
    Alert(
      AlertStore.newId,
      "backlog",
      s"backlog:$now",
      worst,
      "Older open recalls to review",
      AlertRules.backlogDetail(recalls),
      now,
      now.plusHours(due.of(worst)),
      None,
      Some(Answer.worst(recalls.map(_.answer)).text)
    )

  private def earlyAlert(e: EarlyRow, due: DueHours, now: LocalDateTime): Alert =
    val detail = List(
      Some("Announced before FDA classified it. It is not checked against your stock."),
      e.company,
      e.summary.map(clip(_, 240))
    ).flatten.mkString(" ")
    val unclassified = "Not Yet Classified"
    Alert(
      AlertStore.newId,
      "early_notice",
      e.link,
      unclassified,
      clip(e.product.filter(_.trim.nonEmpty).getOrElse(e.title), 120),
      detail,
      now,
      now.plusHours(due.of(unclassified)),
      None,
      None
    )

  /** Stores an alert with the recalls it is about; true when it was new. */
  private def store(a: Alert, recalls: List[SiteRecall]): ConnectionIO[Boolean] =
    AlertStore.raise(a).flatTap { stored =>
      recalls
        .traverse_(r =>
          AlertStore.covers(
            a.alertId,
            r.recallNumber,
            AlertRules.rank(r.classification),
            r.answer == Answer.Affected
          )
        )
        .whenA(stored)
    }

  /** The new alert replaces the recall's earlier ones, so that one recall is not chased twice. */
  private def replace(n: NewAlert, now: LocalDateTime): ConnectionIO[Unit] =
    n.change.traverse_ { why =>
      (AlertStore.alerts, AlertStore.events).tupled.flatMap { (alerts, events) =>
        alerts
          .filter(a =>
            a.recallNumber.contains(n.recall.recallNumber) && a.objectKey != n.key &&
              !events.getOrElse(a.alertId, Nil).exists(_.step == "resolved")
          )
          .traverse_(a =>
            AlertStore
              .record(a.alertId, "resolved", AlertStore.System, Some(s"Replaced by a new alert. $why"), now)
          )
      }
    }

  private def raise(recalls: List[SiteRecall], now: LocalDateTime): ConnectionIO[Int] =
    val today: LocalDate = now.toLocalDate
    for
      settings <- AlertStore.settings
      known <- AlertStore.known
      cleared <- AlertStore.cleared
      cases <- Decisions.cases
      acked <- acknowledged
      found <- Decisions.fresh(recalls, acked)
      alerted <- AlertStore.alerted
      early <- AlertStore.early(today.minusDays(AlertRules.BacklogDays))
      news = found.filter((number, f) => !f.items.forall(alerted.getOrElse(number, Set.empty)))
      judged = cases.filter((_, history) => Decisions.judged(history)).keySet
      times = cleared.groupMapReduce(_._2)(_ => 1)(_ + _)
      plan = withEvidence(AlertRules.plan(recalls, known, judged, today, times), recalls, news)
      single <- plan.single.traverse { n =>
        val number = n.recall.recallNumber
        val alert = recallAlert(n, settings.due, now)
        replace(n, now) *> store(alert, List(n.recall)).flatTap { stored =>
          found
            .get(number)
            .toList
            .flatMap(_.items)
            .traverse_(AlertStore.evidence(alert.alertId, number, _)) *>
            alreadyWorked(alert.alertId, cases.getOrElse(number, Nil), now)
              .whenA(stored && n.change.isEmpty)
        }
      }
      backlog <- Option
        .when(plan.backlog.nonEmpty)(plan.backlog)
        .traverse(old => store(backlogAlert(old, settings.due, now), old))
      announced <- early.traverse(e => store(earlyAlert(e, settings.due, now), Nil))
    yield (single ++ backlog ++ announced).count(identity)

  /** Keeps what every recall that matters here looks like now, closed ones too. */
  private def observe(recalls: List[SiteRecall], now: LocalDateTime): ConnectionIO[Unit] =
    (AlertStore.covered, Decisions.cases).tupled.flatMap { (covered, cases) =>
      Decisions.observe(recalls.map(_.recallNumber) ++ covered.values.flatten ++ cases.keys, now)
    }

  /** When each recall's alert was last acknowledged. */
  private val acknowledged: ConnectionIO[Map[String, LocalDateTime]] =
    (AlertStore.alerts, AlertStore.events, AlertStore.covered).mapN { (alerts, events, covered) =>
      alerts
        .filter(_.kind == "recall")
        .flatMap(a =>
          events
            .getOrElse(a.alertId, Nil)
            .filter(_.step == "acknowledged")
            .flatMap(e => covered.getOrElse(a.alertId, Nil).map(_ -> LocalDateTime.parse(e.at)))
        )
        .groupMapReduce(_._1)(_._2)((x, y) => if x.isAfter(y) then x else y)
    }

  /** The single alerts of the plan, with those that new evidence asks for. */
  private def withEvidence(
      plan: Plan,
      recalls: List[SiteRecall],
      news: Map[String, Fresh]
  ): Plan =
    val planned = plan.single.map(n => n.recall.recallNumber -> n).toMap
    val more = recalls.distinctBy(_.recallNumber).flatMap { r =>
      news.get(r.recallNumber).map { f =>
        val why = (f.words.mkString(". ") + ".") :: planned.get(r.recallNumber).flatMap(_.change).toList
        NewAlert(r, s"${r.recallNumber}:new:${Decisions.mark(f.items)}", Some(why.mkString(" ")))
      }
    }
    Plan(
      plan.single.filterNot(n => news.contains(n.recall.recallNumber)) ++ more,
      plan.backlog.filterNot(r => news.contains(r.recallNumber))
    )

  /** An alert for a recall whose case is already being worked needs no one to say they have seen it. */
  private def alreadyWorked(id: String, history: List[CaseEvent], now: LocalDateTime): ConnectionIO[Unit] =
    history.lastOption.traverse_(e =>
      AlertStore.record(id, "acknowledged", e.user, Some("Already working on the recall case."), now)
    )

  /** Takes back alerts whose recalls turned to `no_match`: resolved, or only noted when a person has
    * acknowledged it. Returns how many were resolved.
    */
  private def noMatch(recalls: List[SiteRecall], now: LocalDateTime): ConnectionIO[Int] =
    val none = recalls.filter(_.answer == Answer.NoMatch).map(_.recallNumber).toSet
    for
      alerts <- AlertStore.alerts
      events <- AlertStore.events
      covered <- AlertStore.covered
      before <- AlertStore.cleared.map(_.toSet)
      fresh = alerts.flatMap(a =>
        covered.getOrElse(a.alertId, Nil).distinct.collect {
          case n if none.contains(n) && !before.contains((a.alertId, n)) => (a.alertId, n)
        }
      )
      _ <- fresh.traverse_((id, n) => AlertStore.clear(id, n, now))
      gone = before ++ fresh
      // every recall of the alert is now no_match, and it is still open
      over = fresh.map(_._1).distinct.filter { id =>
        covered(id).forall(n => gone.contains((id, n))) &&
        !events.getOrElse(id, Nil).exists(_.step == "resolved")
      }
      (acked, open) = over.partition(id => events.getOrElse(id, Nil).exists(_.step == "acknowledged"))
      why = s"No match found as of ${now.toLocalDate} in your purchases and formulary."
      _ <- open.traverse_(id =>
        AlertStore.record(id, "resolved", AlertStore.System, Some(s"Resolved automatically: $why"), now)
      )
      _ <- acked.traverse_(id =>
        AlertStore.record(id, "note", AlertStore.System, Some(s"$why Left open: it was acknowledged."), now)
      )
    yield open.size

  /** Resolves alerts whose recall FDA closed, or whose case was closed after the alert was raised. */
  private def resolve(now: LocalDateTime): ConnectionIO[Int] =
    for
      alerts <- AlertStore.alerts
      events <- AlertStore.events
      covered <- AlertStore.covered
      fda <- AlertStore.closedByFda
      cases <- AlertStore.closedCases
      cleared <- AlertStore.cleared.map(_.toSet)
      over = alerts.flatMap { a =>
        val recalls = covered.getOrElse(a.alertId, Nil)
        def caseClosed(number: String) = cases.get(number).exists(!_.isBefore(a.raisedAt))
        def closed(n: String) = fda.contains(n) || caseClosed(n)
        val done = recalls.exists(closed) && recalls.forall(n => closed(n) || cleared((a.alertId, n)))
        Option.when(done && !events.getOrElse(a.alertId, Nil).exists(_.step == "resolved")) {
          val note =
            if recalls.forall(fda.contains) then "Resolved automatically: FDA has closed the recall."
            else if recalls.forall(caseClosed) then "Resolved automatically: the recall case was closed."
            else "Resolved automatically: every recall in it was closed or has no match."
          a.alertId -> note
        }
      }
      _ <- over.traverse_((id, note) => AlertStore.record(id, "resolved", AlertStore.System, Some(note), now))
    yield over.size

  private def escalate(now: LocalDateTime): ConnectionIO[Int] =
    for
      alerts <- AlertStore.alerts
      events <- AlertStore.events
      late = alerts.filter { a =>
        val steps = events.getOrElse(a.alertId, Nil).map(_.step)
        !steps.contains("escalated") && AlertRules.state(steps, a.dueAt, now) == AlertRules.Overdue
      }
      _ <- late.traverse_(a =>
        AlertStore.record(a.alertId, "escalated", AlertStore.System, Some("Not acknowledged when due."), now)
      )
    yield late.size

  /** The link of an alert on this installation. */
  def link(a: Alert, base: Option[String]): Option[String] =
    base.map { b =>
      a.recallNumber.fold(s"$b/alerts.html")(n =>
        s"$b/case.html?recall=${java.net.URLEncoder.encode(n, "UTF-8")}"
      )
    }

  private def line(a: Alert, base: Option[String]): Line =
    val title = if a.kind == "backlog" then a.detail else a.title
    Line(a.classification, title, a.recallNumber, a.answer, a.dueAt.toString, link(a, base))

  private val First = "new"
  private val Escalation = "escalation"

  /** True when a message of this purpose is still to be sent, and may be tried now. */
  private def due(events: List[AlertEvent], purpose: String, now: LocalDateTime): Boolean =
    val own = events.filter(_.note.exists(_.startsWith(s"$purpose:")))
    val failures = own.filter(_.step == "send_failed")
    !own.exists(_.step == "sent") && failures.lastOption.forall { last =>
      AlertRules.nextAttempt(failures.size, LocalDateTime.parse(last.at)).exists(!now.isBefore(_))
    }

  /** Sends what is due. Returns how many alerts went out and how many did not. */
  private def deliver(
      xa: Transactor[IO],
      now: LocalDateTime,
      sender: Sender,
      base: Option[String]
  ): IO[(Int, Int)] =
    (AlertStore.settings, AlertStore.alerts, AlertStore.events).tupled.transact(xa).flatMap {
      (settings, alerts, events) =>
        // alerts raised before a webhook was set are not sent: turning it on must not flood a channel
        val waiting = alerts
          .filter { a =>
            val state = AlertRules.state(events.getOrElse(a.alertId, Nil).map(_.step), a.dueAt, now)
            settings.since.exists(!a.raisedAt.isBefore(_)) &&
            AlertRules.rank(a.classification) <= AlertRules.rank(settings.minimumClass) &&
            (state == AlertRules.Open || state == AlertRules.Overdue)
          }
          .sortBy(a => (AlertRules.rank(a.classification), a.dueAt))
        val late = waiting.filter(a => events.getOrElse(a.alertId, Nil).exists(_.step == "escalated"))
        def pending(list: List[Alert], purpose: String) =
          list.filter(a => due(events.getOrElse(a.alertId, Nil), purpose, now))

        def post(url: Option[String], list: List[Alert], purpose: String): IO[(Int, Int)] =
          url.filter(_ => list.nonEmpty).fold(IO.pure((0, 0))) { to =>
            val groups = if list.size > SummaryOver then List(list) else list.map(List(_))
            groups
              .traverse { group =>
                val escalation = purpose == Escalation
                val heading =
                  if escalation then "MedSignal: ESCALATED, not acknowledged in time"
                  else if group.size > 1 then s"MedSignal: ${group.size} new recall alerts"
                  else "MedSignal: new recall alert"
                sender
                  .send(to, Payloads.body(settings.kind, heading, escalation, group.map(line(_, base))))
                  .flatMap { result =>
                    group
                      .traverse_ { a =>
                        val failures = events
                          .getOrElse(a.alertId, Nil)
                          .count(e => e.step == "send_failed" && e.note.exists(_.startsWith(s"$purpose:")))
                        val (step, note) = result.fold(
                          why =>
                            (
                              "send_failed",
                              s"$purpose: $why (attempt ${failures + 1} of ${AlertRules.MaxAttempts})"
                            ),
                          _ => ("sent", s"$purpose: message sent")
                        )
                        AlertStore.record(a.alertId, step, AlertStore.System, Some(note), now)
                      }
                      .transact(xa)
                      .as(if result.isRight then (group.size, 0) else (0, group.size))
                  }
              }
              .map(_.foldLeft((0, 0))((x, y) => (x._1 + y._1, x._2 + y._2)))
          }

        for
          first <- post(settings.webhookUrl, pending(waiting.diff(late), First), First)
          again <- post(
            settings.escalationUrl.orElse(settings.webhookUrl),
            pending(late, Escalation),
            Escalation
          )
        yield (first._1 + again._1, first._2 + again._2)
    }
