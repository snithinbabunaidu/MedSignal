package medsignal.raw.reference.communications

import java.sql.Date

/** One FDA Drug Safety Communication as FDA's index lists it. Row of `raw.fda_safety_communication`, unique
  * on `url`. A row that drops off the index is kept.
  *
  * This is not the backtest's answer key: that stays `raw.fda_warning`, made by hand, which names the drugs
  * and reaction terms of each warning. The index gives neither.
  *
  * @param published
  *   the date the index gives
  * @param firstSeen
  *   the day a run first found it
  * @param lastSeen
  *   the last day a run found it
  */
final case class FdaCommunication(
    url: String,
    title: String,
    published: Date,
    firstSeen: Date,
    lastSeen: Date
)
