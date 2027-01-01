// The signal summary of the home page: headline figures, changes of the last run and open Class I recalls.
// Shown only when signals are published; js/home.js calls `SignalsToday.show` when the section is opened.
"use strict";

const SignalsToday = (() => {
  const M = MedSignal, { el } = M;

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

  async function changes(box) {
    const events = await M.getJson("/api/changes");
    M.clear(box);
    if (events.length === 0) {
      box.append(M.empty("No changes since the last run."));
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

  async function classOne(box) {
    const recalls = (await M.getJson("/api/recalls?status=open")).filter(r => r.classification === "Class I");
    M.clear(box);
    if (recalls.length === 0) {
      box.append(M.empty("No open Class I recalls are listed."));
      return;
    }
    box.append(el("ul", { class: "plain" }, recalls.slice(0, 20).map(r => el("li", {}, [
      M.classBadge("Class I"), " ",
      r.rxcui ? M.drugLink(r.rxcui, null, r.productText || r.recallNumber) : (r.productText || r.recallNumber),
      el("div", { class: "small muted", text: `${r.reason ?? ""} · ${r.firm ?? ""} · reported ${r.reportDate}` }),
    ]))));
  }

  async function tiles(box) {
    const overview = await M.getJson("/api/insights/overview");
    let health = null;
    try { health = await M.getJson("/api/health"); } catch (e) { health = null; }
    M.clear(box).append(...Summary.tiles(overview, health, false));
  }

  /** Builds the summary inside `container` and loads it. */
  async function show(container) {
    const tileBox = el("section", { class: "tiles six", "aria-label": "Signal figures" });
    const changeBox = el("div", {}, el("p", { class: "muted", text: "Loading…" }));
    const recallBox = el("div", {}, el("p", { class: "muted", text: "Loading…" }));
    M.clear(container).append(
      M.disclaimer(),
      tileBox,
      el("div", { class: "grid halves" }, [
        el("section", { class: "panel" }, [
          el("div", { class: "panel-head" }, [el("h2", { text: "Changes since the last run" }), el("a", { class: "panel-link", href: "signals.html", text: "All signals" })]),
          changeBox,
        ]),
        el("section", { class: "panel" }, [
          el("div", { class: "panel-head" }, [el("h2", { text: "Open Class I recalls, all drugs" }), el("a", { class: "panel-link", href: "insights.html", text: "All insights" })]),
          recallBox,
        ]),
      ]));
    const parts = [tiles(tileBox), changes(changeBox), classOne(recallBox)];
    const results = await Promise.allSettled(parts);
    [changeBox, recallBox].forEach((box, i) => {
      if (results[i + 1].status === "rejected") M.clear(box).append(M.empty("This could not be loaded.", M.errorText(results[i + 1].reason)));
    });
  }

  return { show };
})();
