package medsignal.api

import cats.effect.IO
import cats.syntax.all.*
import doobie.Transactor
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
    recall.CaseRoutes
    // later tasks add one line each here
  )

  def api(xa: Transactor[IO]): HttpRoutes[IO] = groups.map(_.routes(xa)).reduce(_ <+> _)
