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

  try {
    const health = await M.getJson("/api/health");
    const metrics = M.clear(document.getElementById("metrics"));
    if (health.metrics.length === 0) metrics.append(el("p", { class: "empty", text: "No run recorded yet." }));
    else metrics.append(table(
      [["Stage"], ["Rows in", true], ["Rows out", true], ["Rejected", true], ["Seconds", true], ["Newest data"], ["Run at"]],
      health.metrics.map(m => el("tr", {}, [
        el("td", { text: m.stage }), el("td", { class: "num", text: num(m.rowsIn) }), el("td", { class: "num", text: num(m.rowsOut) }),
        el("td", { class: "num", text: num(m.rowsRejected) }),
        el("td", { class: "num", text: m.durationMs === null ? "–" : (m.durationMs / 1000).toFixed(1) }),
        el("td", { text: m.newestSourceDate ?? "–" }), el("td", { text: (m.recordedAt ?? "–").replace("T", " ").slice(0, 16) }),
      ]))));
    const checks = M.clear(document.getElementById("checks"));
    if (health.checks.length === 0) checks.append(el("p", { class: "empty", text: "No check results published." }));
    else {
      const failed = health.checks.filter(c => c.status === "fail").length;
      checks.append(el("p", { class: "small", text: `${health.checks.length} checks in the last run, ${failed} failed.` }));
      checks.append(table([["Check"], ["Target"], ["Result"], ["Observed", true], ["Message"]], health.checks.map(c => el("tr", {}, [
        el("td", { text: c.check }), el("td", { text: c.target }),
        el("td", {}, M.badge(c.status, c.status === "pass" ? "labeled" : c.status === "fail" ? "unlabeled" : "no_label")),
        el("td", { class: "num", text: c.observed === null ? "–" : num(c.observed) }), el("td", { text: c.message ?? "" }),
      ]))));
    }
    const scores = M.clear(document.getElementById("scores"));
    if (health.extractionScores.length === 0) scores.append(el("p", { class: "empty", text: "No extraction scores yet: the checked label set (L6) is not annotated." }));
    else scores.append(table([["Extractor version"], ["Precision", true], ["Recall", true], ["Negation", true], ["Scored"]],
      health.extractionScores.map(s => el("tr", {}, [
        el("td", { text: s.extractorVersion }), el("td", { class: "num", text: M.percent(s.precision) }),
        el("td", { class: "num", text: M.percent(s.recall) }), el("td", { class: "num", text: M.percent(s.negationAccuracy) }),
        el("td", { text: (s.scoredAt ?? "–").replace("T", " ").slice(0, 16) }),
      ]))));
  } catch (e) { M.showError(e); }
})();
