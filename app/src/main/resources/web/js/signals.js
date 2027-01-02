"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("signals.html");
  document.getElementById("disclaimer").append(M.disclaimer());
  const body = document.querySelector("#signals tbody");
  const classSelect = document.getElementById("f-class");
  const drugsSelect = document.getElementById("f-drugs");
  let ours = null; // the drugs of the site's own list, once it has one
  const labeledSelect = document.getElementById("f-labeled");
  const statusSelect = document.getElementById("f-status");
  const categorySelect = document.getElementById("f-category");
  const clusterSelect = document.getElementById("f-clusters");
  const queueSelect = document.getElementById("f-queue");
  const count = document.getElementById("count");
  const aiBox = document.getElementById("f-ai-box");
  const aiOnly = document.getElementById("f-ai");
  const aiCount = document.getElementById("ai-count");
  const aiNote = document.getElementById("ai-note");
  // the other filters say nothing while the list is the signals waiting for an AI check
  const otherFilters = [labeledSelect, categorySelect, clusterSelect, queueSelect, statusSelect];
  aiOnly.checked = new URLSearchParams(location.search).get("ai") === "check";
  let marks = new Map(); // what the AI reading says about a row: waiting for an answer, or answered
  const knownClasses = new Set();
  const rateHead = document.getElementById("rate-head");
  const rateSort = document.getElementById("rate-sort");
  const rateNote = document.getElementById("rate-note");
  const rateReset = document.getElementById("rate-reset");
  const rateLabel = rateSort.textContent;
  const rateFormat = new Intl.NumberFormat("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  let items = []; // the loaded rows in the order of the answer, by score: { key, tr, rateCell, rate }
  let rateShown = false;
  let rateOrder = null; // null: by score; "descending" or "ascending": by the reporting rate
  let loads = 0;

  const columns = () => (rateShown ? 14 : 13);
  const keyOf = x => JSON.stringify([x.rxcui, x.term]);

  function flags(s) {
    return [s.indicationFlag ? el("span", { class: "flag", title: "The reaction may be the condition treated", text: "indication" }) : null,
      s.spikeFlag ? el("span", { class: "flag", title: "Reports rose sharply in one quarter", text: "spike" }) : null,
      s.groupedTerms ? el("div", { class: "small muted", text: `also ${s.groupedTerms.toLowerCase()}` }) : null,
      s.tier === 1 ? el("span", { class: "flag", title: "On the list of important medical events", text: "important event" }) : null,
      s.singleSender ? el("span", { class: "flag", title: `Nearly every case was sent by ${s.singleSender}`, text: "one sender" }) : null,
      s.copyShare ? el("span", { class: "flag", title: `${M.percent(s.copyShare)} of the cases carry nearly the same list of reactions`, text: "copied reports" }) : null];
  }

  const aiMark = r => AiReader.mark(marks.get(keyOf(r.signal)), r.drugName, r.signal.rxcui, r.signal.term);

  /** The AI reading of the list, or null when it could not be loaded. It never removes a signal. */
  async function loadAi() {
    let ai = null;
    try { ai = await M.getJson("/api/ai/signals"); } catch (e) { ai = null; }
    marks = new Map();
    if (ai && ai.available) {
      for (const w of ai.waiting) marks.set(keyOf(w.row.signal), "waiting");
      for (const d of ai.decided) marks.set(keyOf(d), d.decision);
    }
    return ai;
  }

  const onList = r => !ours || !drugsSelect.value || ours.has(r.signal.rxcui);

  function showAi(ai) {
    const available = Boolean(ai && ai.available);
    aiBox.hidden = !available;
    // with nothing to filter on, the ranked list is shown again
    if (!available) aiOnly.checked = false;
    aiCount.textContent = available ? `(${M.int(ai.waiting.filter(w => onList(w.row)).length)})` : "";
    const filtering = available && aiOnly.checked;
    for (const select of otherFilters) select.disabled = filtering;
    aiNote.hidden = Boolean(ai) && !filtering;
    aiNote.textContent = !ai
      ? "The AI findings could not be loaded, so no row is marked. This does not mean the AI agrees."
      : "Showing every signal where the AI and the rules differ and nobody has decided. The drug filters still work; the others are off.";
  }

  function row(r) {
    const s = r.signal;
    const status = el("td", {}, M.badge(s.triageStatus));
    const buttons = ["review", "escalate", "dismiss"].map(decision => el("button", {
      type: "button",
      "data-decision": decision,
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
    const rateCell = el("td", { class: "num", hidden: !rateShown, text: "–" });
    const tr = el("tr", {}, [
      el("td", {}, M.drugLink(s.rxcui, s.term, r.drugName)),
      el("td", { text: r.drugClass ?? "–" }),
      el("td", { class: "term" }, [M.drugLink(s.rxcui, s.term, s.term),
        s.category ? el("span", { class: "flag", title: "Not a clinical reaction", text: s.category.replace("_", " ") }) : null]),
      el("td", { class: "num" }, [M.int(s.a),
        s.setAsideCases > 0 ? el("div", { class: "small muted", title: "Cases with them, in reports listing 30 or more drugs", text: `${M.int(s.a + s.setAsideCases)} with` }) : null]),
      el("td", { class: "num", text: M.fmt(s.prr, 1) }),
      el("td", { class: "num", text: M.fmt(s.rorLower, 1) }),
      el("td", { class: "num", text: M.percent(s.seriousShare) }),
      el("td", { class: "num", text: M.fmt(s.growth4q, 2) }),
      el("td", { class: "num", text: M.fmt(s.score, 2) }),
      rateCell,
      el("td", {}, [M.badge(s.labeledStatus), M.closeNote(s.closeOnLabel), aiMark(r)]),
      status,
      el("td", {}, flags(s)),
      el("td", {}, el("div", { class: "triage" }, buttons)),
    ]);
    return { key: keyOf(s), tr, rateCell, rate: null };
  }

  function showRateColumn(on) {
    rateShown = on;
    if (!on) rateOrder = null;
    rateHead.hidden = !on;
    rateNote.hidden = !on;
    for (const item of items) item.rateCell.hidden = !on;
  }

  /** Puts the loaded rows in the chosen order: by score as answered, or by the rate with rows without a rate last. */
  function applyOrder() {
    const ordered = rateOrder === null ? items : [...items].sort((x, y) => {
      if (x.rate === null || y.rate === null) return (x.rate === null) - (y.rate === null);
      return rateOrder === "descending" ? y.rate - x.rate : x.rate - y.rate;
    });
    body.append(...ordered.map(item => item.tr));
    rateHead.setAttribute("aria-sort", rateOrder ?? "none");
    rateSort.textContent = rateLabel + (rateOrder === "descending" ? " ▼" : rateOrder === "ascending" ? " ▲" : "");
    rateReset.hidden = rateOrder === null;
  }

  /** The optional rate column. A 404, any other failure or an empty answer leaves the table without it, with no error. */
  async function loadRates(query, load) {
    let rates = null;
    try { rates = await M.getJson(`/api/exposure?${query}`); } catch (e) { rates = null; }
    if (load !== loads) return;
    if (!Array.isArray(rates) || rates.length === 0) {
      if (rateShown) { showRateColumn(false); applyOrder(); }
      return;
    }
    const byKey = new Map(rates.map(x => [keyOf(x), x]));
    for (const item of items) {
      const found = byKey.get(item.key);
      const value = found ? found.reportsPer100kClaims : null;
      item.rate = value === null || value === undefined ? null : Number(value);
      item.rateCell.textContent = item.rate === null ? "–" : rateFormat.format(item.rate);
      item.rateCell.title = !found ? "No rate: no reports in the years Part D covers, or no Part D claims"
        : item.rate === null ? `Too few Part D claims in ${found.year} for a rate`
          : `FAERS reports received in ${found.year} per 100,000 Part D claims of ${found.year}`;
    }
    showRateColumn(true);
    applyOrder();
  }

  /** Why the list is empty. When no signal was ever compared with a label, the label filters can match nothing. */
  async function explainEmpty(load) {
    if (aiOnly.checked) {
      body.append(el("tr", {}, el("td", { colspan: columns() }, M.empty(classSelect.value ? "Nothing in this drug class is waiting for an AI check." : ours && drugsSelect.value ? "Nothing on your drug list is waiting for an AI check." : "Nothing is waiting for an AI check.",
        "This covers only the labels the AI has read. Data health says how many that is."))));
      return;
    }
    const cell = el("td", { colspan: columns() }, M.empty("No signals match these filters.", "Widen a filter above to see more."));
    body.append(el("tr", {}, cell));
    if (!["unlabeled", "labeled", "negated_only"].includes(labeledSelect.value)) return;
    let overview = null;
    try { overview = await M.getJson("/api/insights/overview"); } catch (e) { return; }
    if (load !== loads || Summary.labelsRead(overview)) return;
    const show = el("button", { type: "button", class: "primary", text: "Show signals without a reference label",
      onclick: () => { labeledSelect.value = "no_label"; load_(); } });
    M.clear(cell).append(M.empty("No signal has been compared with a drug label in this database.",
      `All ${M.int(overview.signals)} signals have the status "No reference label", so none can be listed as on or off the label. They appear here once the label-reading step of the pipeline has been published.`,
      show));
  }

  async function load_() {
    const current = ++loads;
    const query = new URLSearchParams({ limit: "500" });
    if (classSelect.value) query.set("class", classSelect.value);
    if (labeledSelect.value) query.set("labeled", labeledSelect.value);
    if (statusSelect.value) query.set("status", statusSelect.value);
    if (ours && drugsSelect.value) query.set("drugs", drugsSelect.value);
    query.set("category", categorySelect.value);
    if (clusterSelect.value) query.set("clusters", clusterSelect.value);
    if (queueSelect.value) query.set("queue", queueSelect.value);
    M.clear(body).append(el("tr", {}, el("td", { colspan: columns(), class: "muted", text: "Loading…" })));
    items = [];
    try {
      const ai = await loadAi();
      if (current !== loads) return;
      showAi(ai);
      const filtering = aiOnly.checked;
      let rows = filtering ? ai.waiting.map(w => w.row) : await M.getJson(`/api/signals?${query}`);
      if (current !== loads) return;
      for (const r of rows) if (r.drugClass && !knownClasses.has(r.drugClass)) {
        knownClasses.add(r.drugClass);
      }
      const chosen = classSelect.value;
      M.clear(classSelect).append(el("option", { value: "", text: "All classes" }),
        ...[...knownClasses].sort().map(c => el("option", { value: c, selected: c === chosen, text: c })));
      if (filtering && chosen) rows = rows.filter(r => r.drugClass === chosen);
      if (filtering) rows = rows.filter(onList);
      M.clear(body);
      if (rows.length === 0) explainEmpty(current);
      else {
        items = rows.map(row);
        body.append(...items.map(item => item.tr));
      }
      count.textContent = `${M.int(rows.length)} signal${rows.length === 1 ? "" : "s"}${!filtering && rows.length === 500 ? " (first 500)" : ""}`;
    } catch (e) {
      if (current !== loads) return;
      M.clear(body);
      M.showError(e);
      return;
    }
    // the rates are asked for with the filters of the ranked list, so the waiting list is shown without them
    if (aiOnly.checked) { if (rateShown) { showRateColumn(false); applyOrder(); } }
    else if (items.length > 0) await loadRates(query, current);
  }

  M.getJson("/api/signals/scope").then(scope => {
    if (!scope.setAsideManyDrugs) return;
    const note = document.getElementById("scope-note");
    note.textContent = `${M.int(scope.setAsideManyDrugs)} reports listing 30 or more drugs are set aside from every count. Where one mentions a row's drug and reaction, the count with them is shown under Cases.`;
    note.hidden = false;
  }).catch(() => {});

  rateSort.addEventListener("click", () => {
    rateOrder = rateOrder === null ? "descending" : rateOrder === "descending" ? "ascending" : null;
    applyOrder();
  });
  rateReset.addEventListener("click", () => {
    rateOrder = null;
    applyOrder();
    rateSort.focus();
  });

  /** The site's own drug list, when it has one. Without an answer every drug is listed, as the page then says. */
  async function loadOurs() {
    try {
      const list = await M.getJson("/api/signals/drugs");
      if (!list) return;
      ours = new Set(list.drugs);
      document.getElementById("f-drugs-box").hidden = false;
    } catch (e) { ours = null; }
  }

  // the class filter lists every class of the formulary; if that call fails, the classes of one wide request
  M.getJson("/api/insights/classes")
    .then(classes => classes.forEach(c => c.drugClass && knownClasses.add(c.drugClass)))
    .catch(() => M.getJson("/api/signals?limit=1000")
      .then(rows => rows.forEach(r => r.drugClass && knownClasses.add(r.drugClass)))
      .catch(() => {}))
    .then(loadOurs)
    .finally(load_);
  [classSelect, drugsSelect, labeledSelect, statusSelect, categorySelect, clusterSelect, queueSelect, aiOnly].forEach(s => s.addEventListener("change", load_));
})();
