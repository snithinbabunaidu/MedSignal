package medsignal.api

import cats.effect.IO
import cats.syntax.all.*
import doobie.{ConnectionIO, Transactor}
import medsignal.api.changes.ChangesRoutes
import medsignal.api.drugs.DrugsRoutes
import medsignal.api.health.HealthRoutes
import medsignal.api.recalls.RecallsRoutes
import medsignal.api.signals.SignalsRoutes
import medsignal.api.triage.TriageRoutes
import org.http4s.HttpRoutes

/** The route list. A later task adds one line here. */
object Routes:

  val groups: List[RouteGroup] = List(
    ChangesRoutes,
    SignalsRoutes,
    DrugsRoutes,
    RecallsRoutes,
    HealthRoutes,
    exposure.ExposureRoutes,
    trials.TrialsRoutes,
    insights.InsightsRoutes,
    TriageRoutes,
    site.SiteRoutes,
    site.WatchRoutes,
    recall.RecallExportRoutes,
    recall.CaseRoutes,
    auth.Auth,
    jobs.Jobs,
    feed.FeedRoutes,
    scan.ScanRoutes,
    purchases.PurchaseRoutes,
    alerts.AlertRoutes,
    pulls.PullRoutes,
    reports.ReportRoutes,
    shortages.ShortageRoutes,
    home.HomeRoutes,
    recalllist.RecallListRoutes,
    ai.AiRoutes
    // later tasks add one line each here
  )

  /** The tables the app writes itself; the publish job does not touch them. */
  val ensureTables: ConnectionIO[Unit] =
    Database.ensureTriageTable *> site.SiteRoutes.ensureTables *> recall.CaseRoutes.ensureTables *>
      auth.Auth.ensureTables *> jobs.Jobs.ensureTables *> feed.FeedRoutes.ensureTables *>
      scan.ScanRoutes.ensureTables *> purchases.PurchaseRoutes.ensureTables *>
      alerts.AlertRoutes.ensureTables *> pulls.PullRoutes.ensureTables *>
      reports.ReportRoutes.ensureTables *> shortages.ShortageRoutes.ensureTables *>
      home.HomeRoutes.ensureTables *> ai.AiRoutes.ensureTables *>
      signalfile.SignalFileLoads.ensureTable

  /** Every route, without sign-in. What the app serves is `Auth.protect(xa)(api(xa))`. */
  def api(xa: Transactor[IO]): HttpRoutes[IO] = groups.map(_.routes(xa)).reduce(_ <+> _)
