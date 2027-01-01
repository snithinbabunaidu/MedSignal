package medsignal.triage

import java.sql.Timestamp

/** One decision a safety officer made about a signal in the application. Row of results `TriageDecision`,
  * unique on `eventId`. A decision is stored once and never changed; the newest one per (`rxcui`, `term`) is
  * the signal's triage status.
  *
  * @param decision
  *   `review`, `escalate` or `dismiss`
  * @param user
  *   who decided, as typed in the application
  * @param cases
  *   the signal's cases when the decision was made; unknown for a decision made before they were stored
  */
final case class TriageDecision(
    eventId: String,
    rxcui: String,
    term: String,
    decision: String,
    note: Option[String],
    user: String,
    decidedAt: Timestamp,
    cases: Option[Long] = None
)
