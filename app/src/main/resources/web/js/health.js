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

  const JOBS = { "recall-feed": "FDA recalls", "early-notices": "Early notices on fda.gov", shortages: "FDA drug shortages", alerts: "Matching with your purchases" };
  const every = minutes => (minutes % 60 === 0 ? `every ${minutes === 60 ? "hour" : `${minutes / 60} hours`}` : `every ${minutes} minutes`);

  async function showFeed() {
    const [feed, jobs] = await Promise.all([M.getJson("/api/feed"), M.getJson("/api/jobs")]);
    const note = document.getElementById("feed-note");
    note.textContent = feed.message;
    note.classList.toggle("note", !feed.stale && feed.recalls > 0);
    note.hidden = false;
    M.clear(document.getElementById("feed")).append(
      M.tile("clock", "yellow", "Last checked with the FDA", feed.lastSuccessAt ? M.when(feed.lastSuccessAt) : "Never", "the time of the last load that worked"),
      M.tile("list", "slate", "Newest FDA report", feed.latestReportDate ?? "–", "the date the FDA gives"),
      M.tile("layers", "", "Recalls loaded", M.int(feed.recalls), `${M.int(feed.open)} still open`));
    M.clear(document.getElementById("jobs")).append(table([["What"], ["Runs"], ["Result"], ["Last run (UTC)"], ["Last success (UTC)"], ["Message"]],
      jobs.map(j => el("tr", {}, [
        el("td", { text: JOBS[j.name] ?? j.name }), el("td", { class: "nowrap", text: every(j.everyMinutes) }),
        el("td", {}, j.lastOk === null ? "Not run yet" : M.badge(j.lastOk ? "Worked" : "Failed", tone(j.lastOk ? "pass" : "fail"))),
        el("td", { class: "nowrap", text: M.when(j.lastAt) }), el("td", { class: "nowrap", text: M.when(j.lastSuccessAt) }), el("td", { text: j.message ?? "" }),
      ]))));
  }

  const refresh = document.getElementById("refresh");
  refresh.addEventListener("click", async () => {
    refresh.disabled = true;
    try {
      const answer = await M.postJson("/api/feed/refresh", {});
      M.toast(answer.message);
      // the page follows the run for a while; it can also be left
      for (let i = 0; i < 24; i += 1) {
        await new Promise(r => setTimeout(r, 5000));
        await showFeed();
      }
    } catch (e) { M.showError(e); } finally { refresh.disabled = false; }
  });

  try { await showFeed(); } catch (e) { M.showError(e); }

  /** How far the AI reader got with the labels. Hidden while nothing is published; a failure says so. */
  async function showAiReading() {
    const box = document.getElementById("ai-reading");
    let health;
    try { health = await M.getJson("/api/ai/health"); } catch (e) {
      box.hidden = false;
      M.clear(document.getElementById("ai-scores")).append(M.empty("The AI reading could not be loaded.", M.errorText(e)));
      return;
    }
    if (!health.available) return;
    const s = health.summary;
    box.hidden = false;
    M.clear(document.getElementById("ai-tiles")).append(
      M.tile("layers", "", "Labels read in full", `${M.int(s.full)} of ${M.int(s.labels)}`, `${M.int(s.partly)} read in part, ${M.int(s.unread)} not read`),
      M.tile("alert", "orange", "Sections failed", M.int(s.sectionsFailed), `${M.int(s.sectionsRead)} of ${M.int(s.sectionsTotal)} sections read`),
      M.tile("search", "yellow", "Quotes not found in the label", M.int(s.quotesMissing), `the check for made-up quotes, on ${M.int(s.claims)} claims`),
      M.tile("info", "slate", "Model", s.models.join("; ") || "–", s.lastReadAt ? `last read ${M.when(s.lastReadAt)} (UTC)` : "nothing read yet"));
    const scores = M.clear(document.getElementById("ai-scores"));
    if (health.scores.length === 0) {
      scores.append(M.empty("No scores published.", "The AI reader has not been scored on a checked set, so how often it is right is not known."));
    } else scores.append(table(
      [["Checked set"], ["Labels", true], ["Precision", true], ["Recall", true], ["Quotes not found", true], ["Model"], ["Scored"]],
      health.scores.map(x => el("tr", {}, [
        el("td", { text: x.checkedSet.replace(/_/g, " ") }), el("td", { class: "num", text: num(x.labels) }),
        el("td", { class: "num", text: M.percent(x.precision) }), el("td", { class: "num", text: M.percent(x.recall) }),
        el("td", { class: "num", text: num(x.quotesMissing) }),
        el("td", { text: `${x.model}, prompt version ${x.promptVersion}` }),
        el("td", { class: "num nowrap", text: M.when(x.scoredAt) }),
      ]))));
  }
  await showAiReading();

  try {
    // an install without the pipeline has none of its tables, which is not a fault
    const health = await M.getJson("/api/health").catch(e => {
      if (e.status === 503) return { metrics: [], checks: [], extractionScores: [] };
      throw e;
    });
    const ran = health.metrics.length + health.checks.length + health.extractionScores.length > 0;
    document.getElementById("no-pipeline").hidden = ran;
    document.getElementById("pipeline").hidden = !ran;
    if (!ran) return;
    const failed = health.checks.filter(c => c.status === "fail").length;
    const passed = health.checks.filter(c => c.status === "pass").length;
    // a warning never stops a run, but it is not a pass
    const warned = health.checks.filter(c => c.status === "warn").length;
    const lastRun = health.metrics.map(m => m.recordedAt).filter(Boolean).sort().pop();
    const rejected = health.metrics.reduce((sum, m) => sum + (m.rowsRejected ?? 0), 0);
    M.clear(document.getElementById("tiles")).append(
      M.tile("layers", "", "Stages with a run", M.int(health.metrics.length), "the newest run of each is listed below"),
      M.tile("clock", "yellow", "Last run", lastRun ? M.when(lastRun) : "–", lastRun ? "the newest run of any stage" : "No run recorded yet"),
      health.checks.length === 0
        ? M.tile("check", "slate", "Checks passed", "–", "No check results are published")
        : M.tile("check", failed > 0 ? "magenta" : "green", "Checks passed", `${M.int(passed)} of ${M.int(health.checks.length)}`,
          [failed > 0 ? `${M.int(failed)} failed` : "none failed", warned > 0 ? `${M.int(warned)} with a warning` : null].filter(Boolean).join(", ")),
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
        el("td", {}, M.badge(c.status === "warn" ? "warning" : c.status, tone(c.status))),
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
