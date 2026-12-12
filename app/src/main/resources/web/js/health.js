"use strict";
(async () => {
  const M = MedSignal, { el } = M;
  M.header("health.html");

  function table(headers, rows) {
    return el("div", { class: "table-wrap" }, el("table", {}, [
      el("thead", {}, el("tr", {}, headers.map(([h, num]) => el("th", { scope: "col", class: num ? "num" : null, text: h })))),
      el("tbody", {}, rows),
    ]));
  }
  const num = v => (v === null || v === undefined ? "–" : Number(v).toLocaleString("en-US"));
  const tone = status => (status === "pass" ? "pass" : status === "fail" ? "fail" : "skipped");

  try {
    const health = await M.getJson("/api/health");
    const failed = health.checks.filter(c => c.status === "fail").length;
    const passed = health.checks.filter(c => c.status === "pass").length;
    const lastRun = health.metrics.map(m => m.recordedAt).filter(Boolean).sort().pop();
    const rejected = health.metrics.reduce((sum, m) => sum + (m.rowsRejected ?? 0), 0);
    M.clear(document.getElementById("tiles")).append(
      M.tile("layers", "", "Stages with a run", M.int(health.metrics.length), "the newest run of each is listed below"),
      M.tile("clock", "yellow", "Last run", lastRun ? M.when(lastRun) : "–", lastRun ? "the newest run of any stage" : "No run recorded yet"),
      health.checks.length === 0
        ? M.tile("check", "slate", "Checks passed", "–", "No check results are published")
        : M.tile("check", failed > 0 ? "magenta" : "green", "Checks passed", `${M.int(passed)} of ${M.int(health.checks.length)}`,
          failed > 0 ? `${M.int(failed)} failed` : "none failed"),
      M.tile("alert", "orange", "Rows rejected", M.int(rejected), "across the newest run of every stage"));

    const metrics = M.clear(document.getElementById("metrics"));
    if (health.metrics.length === 0) {
      metrics.append(M.empty("No run recorded yet.", "Each stage writes one row here when it runs: rows in, rows out, rows rejected and how long it took."));
    } else metrics.append(table(
      [["Stage"], ["Rows in", true], ["Rows out", true], ["Rejected", true], ["Seconds", true], ["Newest data"], ["Run at"]],
      health.metrics.map(m => el("tr", {}, [
        el("td", { text: m.stage }), el("td", { class: "num", text: num(m.rowsIn) }), el("td", { class: "num", text: num(m.rowsOut) }),
        el("td", { class: "num", text: num(m.rowsRejected) }),
        el("td", { class: "num", text: m.durationMs === null ? "–" : (m.durationMs / 1000).toFixed(1) }),
        el("td", { text: m.newestSourceDate ?? "–" }), el("td", { class: "num nowrap", text: M.when(m.recordedAt) }),
      ]))));
    const checks = M.clear(document.getElementById("checks"));
    if (health.checks.length === 0) {
      checks.append(M.empty("No check results published.", "The data checks run as a pipeline stage; their results appear here after that stage has run and been published."));
    } else {
      checks.append(el("p", { class: "small", text: `${health.checks.length} checks in the last run, ${failed} failed.` }));
      checks.append(table([["Check"], ["Target"], ["Result"], ["Observed", true], ["Message"]], health.checks.map(c => el("tr", {}, [
        el("td", { text: c.check }), el("td", { text: c.target }),
        el("td", {}, M.badge(c.status, tone(c.status))),
        el("td", { class: "num", text: c.observed === null ? "–" : num(c.observed) }), el("td", { text: c.message ?? "" }),
      ]))));
    }
    const scores = M.clear(document.getElementById("scores"));
    if (health.extractionScores.length === 0) {
      scores.append(M.empty("No extraction scores yet.", "The checked label set (L6) is not annotated, so the label extractor has nothing to be scored against."));
    } else scores.append(table([["Extractor version"], ["Precision", true], ["Recall", true], ["Negation", true], ["Scored"]],
      health.extractionScores.map(s => el("tr", {}, [
        el("td", { text: s.extractorVersion }), el("td", { class: "num", text: M.percent(s.precision) }),
        el("td", { class: "num", text: M.percent(s.recall) }), el("td", { class: "num", text: M.percent(s.negationAccuracy) }),
        el("td", { class: "num nowrap", text: M.when(s.scoredAt) }),
      ]))));
  } catch (e) { M.showError(e); }
})();
