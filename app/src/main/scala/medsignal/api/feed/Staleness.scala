package medsignal.api.feed

import java.time.{LocalDate, LocalDateTime}

/** How current the recall list is, for every page that says so. Pure.
  *
  * `stale` is our own failure: the last check that worked is over a day old, or there never was one.
  * `sourceQuiet` is not: we checked, and the FDA has published nothing for a while.
  */
final case class Staleness(stale: Boolean, sourceQuiet: Boolean)

object Staleness:

  val MaxHoursSinceRun = 24L
  val MaxDaysSinceReport = 14L

  def of(
      latestReport: Option[LocalDate],
      lastSuccess: Option[LocalDateTime],
      now: LocalDateTime
  ): Staleness =
    val stale = lastSuccess.forall(_.isBefore(now.minusHours(MaxHoursSinceRun)))
    val quiet = latestReport.exists(_.isBefore(now.toLocalDate.minusDays(MaxDaysSinceReport)))
    Staleness(stale, !stale && quiet)
