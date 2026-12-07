"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("signals.html");
  document.getElementById("disclaimer").append(M.disclaimer());
  const body = document.querySelector("#signals tbody");
  const classSelect = document.getElementById("f-class");
  const labeledSelect = document.getElementById("f-labeled");
  const statusSelect = document.getElementById("f-status");
  const count = document.getElementById("count");
  const knownClasses = new Set();

  function flags(s) {
    return [s.indicationFlag ? el("span", { class: "flag", title: "The reaction may be the condition treated", text: "indication" }) : null,
      s.spikeFlag ? el("span", { class: "flag", title: "Reports rose sharply in one quarter", text: "spike" }) : null];
  }

  function row(r) {
    const s = r.signal;
    const status = el("td", {}, M.badge(s.triageStatus));
    const buttons = ["review", "escalate", "dismiss"].map(decision => el("button", {
      type: "button",
      "aria-label": `${decision} ${r.drugName} ${s.term}`,
      text: decision[0].toUpperCase() + decision.slice(1),
      onclick: async (event) => {
        const button = event.currentTarget;
        button.disabled = true;
        try {
          const stored = await M.triage(s.rxcui, s.term, decision, null);
          if (stored) { s.triageStatus = stored.decision; M.clear(status).append(M.badge(stored.decision)); }
        } catch (e) { M.showError(e); } finally { button.disabled = false; }
      },
    }));
    return el("tr", {}, [
      el("td", {}, M.drugLink(s.rxcui, s.term, r.drugName)),
      el("td", { text: r.drugClass ?? "–" }),
      el("td", {}, M.drugLink(s.rxcui, s.term, s.term)),
      el("td", { class: "num", text: s.a }),
      el("td", { class: "num", text: M.fmt(s.prr, 1) }),
      el("td", { class: "num", text: M.fmt(s.rorLower, 1) }),
      el("td", { class: "num", text: M.percent(s.seriousShare) }),
      el("td", { class: "num", text: M.fmt(s.growth4q, 2) }),
      el("td", { class: "num", text: M.fmt(s.score, 2) }),
      el("td", {}, M.badge(s.labeledStatus)),
      status,
      el("td", {}, flags(s)),
      el("td", {}, el("div", { class: "triage" }, buttons)),
    ]);
  }

  async function load() {
    const query = new URLSearchParams({ limit: "500" });
    if (classSelect.value) query.set("class", classSelect.value);
    if (labeledSelect.value) query.set("labeled", labeledSelect.value);
    if (statusSelect.value) query.set("status", statusSelect.value);
    M.clear(body).append(el("tr", {}, el("td", { colspan: 13, class: "muted", text: "Loading…" })));
    try {
      const rows = await M.getJson(`/api/signals?${query}`);
      for (const r of rows) if (r.drugClass && !knownClasses.has(r.drugClass)) {
        knownClasses.add(r.drugClass);
      }
      const chosen = classSelect.value;
      M.clear(classSelect).append(el("option", { value: "", text: "All classes" }),
        ...[...knownClasses].sort().map(c => el("option", { value: c, selected: c === chosen, text: c })));
      M.clear(body);
      if (rows.length === 0) body.append(el("tr", {}, el("td", { colspan: 13, class: "muted", text: "No signals match these filters." })));
      else body.append(...rows.map(row));
      count.textContent = `${rows.length} signal${rows.length === 1 ? "" : "s"}${rows.length === 500 ? " (first 500)" : ""}`;
    } catch (e) {
      M.clear(body);
      M.showError(e);
    }
  }

  // classes for the filter come from the loaded rows; one wide request fills the list at the start
  M.getJson("/api/signals?limit=1000").then(rows => {
    rows.forEach(r => r.drugClass && knownClasses.add(r.drugClass));
  }).catch(() => {}).finally(load);
  [classSelect, labeledSelect, statusSelect].forEach(s => s.addEventListener("change", load));
})();
