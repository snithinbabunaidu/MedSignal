// The headline tiles shared by Today and Insights. Every figure is read from the API answers passed in.
"use strict";

const Summary = (() => {
  const M = MedSignal;

  const count = (list, status) => (list.find(x => x.status === status) || { signals: 0 }).signals;

  /** True when at least one signal was compared with a label; false when every signal is `no_label`. */
  function labelsRead(overview) {
    return overview.labeled.some(x => x.status !== "no_label" && x.signals > 0);
  }

  function metric(health, stage) {
    return health ? health.metrics.find(m => m.stage === stage) : null;
  }

  function lastRun(health) {
    if (!health || health.metrics.length === 0) return null;
    return health.metrics.map(m => m.recordedAt).filter(Boolean).sort().pop() || null;
  }

  /** The tiles in display order. `health` may be null when that call failed; `full` adds the Insights-only ones. */
  function tiles(overview, health, full) {
    const open = count(overview.triage, "open");
    const decided = overview.signals - open;
    const openRecalls = overview.openRecalls.reduce((sum, r) => sum + r.recalls, 0);
    const classOne = (overview.openRecalls.find(r => r.classification === "Class I") || { recalls: 0 }).recalls;
    const faers = metric(health, "raw.faers");
    const cases = metric(health, "clean.case");
    const list = [
      M.tile("pill", "", "Drugs monitored", M.int(overview.drugs),
        `in ${M.int(overview.drugClasses)} drug classes`),
      M.tile("pulse", "violet", "Signals", M.int(overview.signals),
        `${M.int(overview.reactions)} reactions across ${M.int(overview.drugsWithSignals)} drugs`),
      labelsRead(overview)
        ? M.tile("tag", "orange", "Not on the label", M.int(count(overview.labeled, "unlabeled")),
          `${M.int(count(overview.labeled, "labeled"))} ${count(overview.labeled, "labeled") === 1 ? "is" : "are"} on the label`)
        : M.tile("tag", "slate", "Not on the label", "–", "Labels have not been compared in this database"),
      M.tile("inbox", "aqua", "Open for review", M.int(open),
        decided > 0 ? `${M.int(decided)} already triaged` : "No triage decisions recorded yet"),
      overview.recallsPublished === null || overview.recallsPublished === undefined || overview.recallsPublished === 0
        ? M.tile("shield", "slate", "Open recalls", "–", "No recalls are published in this database")
        : M.tile("shield", "magenta", "Open recalls", M.int(openRecalls), `${M.int(classOne)} ${classOne === 1 ? "is" : "are"} Class I`),
      M.tile("calendar", "green", "Newest FAERS quarter", faers && faers.newestSourceDate ? faers.newestSourceDate : "–",
        overview.publishedAt ? `Published ${M.when(overview.publishedAt)}` : "Publish time not recorded"),
    ];
    if (!full) return list;
    return list.concat([
      M.tile("database", "", "FAERS cases loaded", cases && cases.rowsOut !== null ? M.compact(cases.rowsOut) : "–",
        cases && cases.rowsOut !== null ? `${M.int(cases.rowsOut)} cases in the clean layer` : "The clean.case stage has no recorded run"),
      M.tile("clock", "yellow", "Last pipeline run", lastRun(health) ? M.when(lastRun(health)) : "–",
        health ? `${M.int(health.metrics.length)} ${health.metrics.length === 1 ? "stage has" : "stages have"} a recorded run` : "Pipeline health could not be read"),
    ]);
  }

  return { tiles, count, labelsRead, lastRun, metric };
})();
