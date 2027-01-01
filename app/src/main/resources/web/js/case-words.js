"use strict";
// how cases and pull requests read, for the case page, the list of cases and the pulls page
const CaseWords = (() => {
  const STEPS = { assess: "Assessed", ask: "Units asked", pull: "Pulled", notify: "Notified", return: "Returned", replace: "Replaced", close: "Closed", note: "Note" };
  const ACTIONS = { assess: "Assess", pull: "Record that stock was pulled", notify: "Record staff notified", return: "Record returned to supplier", replace: "Record replaced", close: "Close the case" };
  const ASSESSMENTS = { affects_us: "Affects us", not_us: "Not us", cannot_tell: "Cannot tell" };
  const TONES = { affects_us: "class-i", cannot_tell: "class-ii", not_us: "class-iii" };
  const STATES = { waiting: ["Waiting", "open"], overdue: ["Overdue", "class-i"], confirmed: ["Confirmed", "pass"], cancelled: ["Cancelled", "dismiss"] };
  const link = number => `case.html?${new URLSearchParams({ recall: number })}`;
  const badge = (assessment, closed) => MedSignal.badge(`${closed ? "Closed: " : ""}${ASSESSMENTS[assessment] ?? assessment}`, TONES[assessment]);
  const stateBadge = state => MedSignal.badge(...(STATES[state] ?? [state, ""]));

  /** "4 of 6 units confirmed, 2 waiting, 1 overdue", or "" when no unit was asked. */
  function summary(p) {
    if (!p || p.total === 0) return "";
    return [`${p.confirmed} of ${p.total} ${p.total === 1 ? "unit" : "units"} confirmed`,
      p.waiting ? `${p.waiting} waiting` : null, p.overdue ? `${p.overdue} overdue` : null].filter(Boolean).join(", ");
  }

  /** A stored time, which is UTC, in this device's own time, with the zone named. */
  function at(text) {
    if (!text) return "–";
    const date = new Date(`${String(text).slice(0, 19)}Z`);
    if (Number.isNaN(date.getTime())) return String(text);
    return date.toLocaleString(undefined, { year: "numeric", month: "short", day: "numeric", hour: "2-digit", minute: "2-digit", timeZoneName: "short" });
  }

  const dashed = n => n.kind === "ndc11" ? `${n.code.slice(0, 5)}-${n.code.slice(5, 9)}-${n.code.slice(9)}`
    : n.kind === "ndc9" ? `${n.code.slice(0, 5)}-${n.code.slice(5)}` : n.code;
  const ndcs = recall => recall.ndcs.map(dashed).join(", ") || "none could be read: check the product text";
  const lots = recall => {
    const before = recall.allLots ? "The recall says all lots. " : recall.lotRange ? "The recall gives a range of lots; only its ends are listed. " : "";
    return before + (recall.lots.join(", ") || (recall.allLots ? "" : "none could be read: check the code text"));
  };

  return { STEPS, ACTIONS, ASSESSMENTS, link, badge, stateBadge, summary, at, ndcs, lots };
})();
