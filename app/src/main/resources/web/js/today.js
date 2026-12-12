"use strict";
(async () => {
  const M = MedSignal, { el } = M;
  M.header("index.html");
  document.getElementById("disclaimer").append(M.disclaimer());

  const KINDS = [
    ["new_signal", "New signals"],
    ["signal_labeled", "Signals now on the label"],
    ["label_updated", "Label updates"],
    ["recall_opened", "Recalls opened"],
    ["recall_closed", "Recalls closed"],
  ];

  function describe(e) {
    switch (e.kind) {
      case "new_signal": return `${e.objectKey.split("|")[1] || e.objectKey}, score ${e.after ?? "–"}`;
      case "signal_labeled": return `${e.objectKey.split("|")[1] || e.objectKey} is now on the label`;
      case "label_updated": return `label ${e.objectKey}: version ${e.before} to ${e.after}`;
      case "recall_opened": return `recall ${e.objectKey} (${e.after ?? "open"})`;
      case "recall_closed": return `recall ${e.objectKey}: ${e.before} to ${e.after}`;
      default: return e.objectKey;
    }
  }

  async function changes() {
    const box = M.clear(document.getElementById("changes"));
    const events = await M.getJson("/api/changes");
    if (events.length === 0) {
      box.append(M.empty("No changes since the last run.",
        "New signals, label updates and recalls are listed here after a pipeline run finds a difference from the run before it."));
      return;
    }
    box.append(el("p", { class: "small muted", text: `Run of ${events[0].runDate}` }));
    for (const [kind, title] of KINDS) {
      const these = events.filter(e => e.kind === kind);
      if (these.length === 0) continue;
      box.append(el("h3", { text: `${title} (${these.length})` }));
      box.append(el("ul", { class: "plain" }, these.map(e => {
        const term = e.kind.startsWith("signal") || e.kind === "new_signal" ? e.objectKey.split("|")[1] : null;
        return el("li", {}, e.rxcui ? M.drugLink(e.rxcui, term, describe(e)) : describe(e));
      })));
    }
  }

  async function freshness() {
    const box = M.clear(document.getElementById("freshness"));
    const health = await M.getJson("/api/health");
    if (health.metrics.length === 0) {
      box.append(M.empty("No pipeline run recorded yet.", "Each stage writes its row counts and the date of its newest data when it runs."));
      return health;
    }
    const rows = health.metrics.filter(m => m.newestSourceDate || m.stage.startsWith("raw."));
    box.append(el("div", { class: "table-wrap" }, el("table", { class: "compact" }, [
      el("thead", {}, el("tr", {}, [el("th", { scope: "col", text: "Stage" }), el("th", { scope: "col", text: "Newest data" }), el("th", { scope: "col", text: "Last run" })])),
      el("tbody", {}, (rows.length ? rows : health.metrics).map(m => el("tr", {}, [
        el("td", { text: m.stage }), el("td", { text: m.newestSourceDate ?? "–" }), el("td", { class: "num nowrap", text: M.when(m.recordedAt) }),
      ]))),
    ])));
    return health;
  }

  async function classOne() {
    const box = M.clear(document.getElementById("class1"));
    const recalls = (await M.getJson("/api/recalls?status=open")).filter(r => r.classification === "Class I");
    if (recalls.length === 0) {
      box.append(M.empty("No open Class I recalls.",
        "Class I is the FDA's most serious recall class. Open recalls of every class are on the Recalls page."));
      return;
    }
    box.append(el("ul", { class: "plain" }, recalls.map(r => el("li", {}, [
      M.classBadge("Class I"), " ",
      r.rxcui ? M.drugLink(r.rxcui, null, r.productText || r.recallNumber) : (r.productText || r.recallNumber),
      el("div", { class: "small muted", text: `${r.reason ?? ""} · ${r.firm ?? ""} · reported ${r.reportDate}` }),
    ]))));
  }

  // the headline tiles need the overview; the health answer only fills two of them, so its failure is not one here
  async function tiles(healthAnswer) {
    const box = document.getElementById("tiles");
    const overview = await M.getJson("/api/insights/overview");
    const health = await healthAnswer.catch(() => null);
    M.clear(box).append(...Summary.tiles(overview, health, false));
  }

  const healthAnswer = freshness();
  const results = await Promise.allSettled([changes(), classOne(), healthAnswer, tiles(healthAnswer)]);
  const failed = results.find(r => r.status === "rejected");
  if (failed) M.showError(failed.reason);
})();
