"use strict";
(async () => {
  const M = MedSignal, { el } = M;
  M.header("signals.html");
  document.getElementById("disclaimer").append(M.disclaimer());
  const params = new URLSearchParams(location.search);
  const rxcui = params.get("rxcui");
  const wantedTerm = (params.get("term") || "").toUpperCase();
  const list = document.getElementById("signal-list");
  const evidence = document.getElementById("evidence");
  const components = document.getElementById("components");
  const triageStatus = document.getElementById("triage-status");
  let detail = null;
  let selected = null;

  if (!rxcui) { M.showError(new Error("No drug was given in the address (rxcui).")); return; }

  function components_(s) {
    M.clear(components);
    const facts = [
      ["Cases (a)", M.int(s.a)], ["PRR", M.fmt(s.prr, 2)], ["Chi-square", M.fmt(s.chiSquare, 1)],
      ["ROR (95% CI)", `${M.fmt(s.ror, 2)} (${M.fmt(s.rorLower, 2)} to ${M.fmt(s.rorUpper, 2)})`],
      ["Serious share", M.percent(s.seriousShare)], ["Growth, 4 quarters", M.fmt(s.growth4q, 2)],
      ["Score", M.fmt(s.score, 3)], ["First flagged", s.firstFlaggedQuarter ?? "–"],
      ["Flags", [s.indicationFlag ? "indication" : null, s.spikeFlag ? "spike" : null].filter(Boolean).join(", ") || "none"],
    ];
    for (const [k, v] of facts) components.append(el("dt", { text: k }), el("dd", { text: v }));
  }

  /** Every decision made on the signal, newest first. */
  async function history_(s) {
    const box = document.getElementById("history");
    try {
      const events = await M.getJson(`/api/triage?${new URLSearchParams({ rxcui, term: s.term })}`);
      if (selected !== s) return;
      M.clear(box);
      if (!events.length) { box.append(el("p", { class: "muted small", text: "No decision yet." })); return; }
      box.append(el("ul", { class: "small" }, events.map(e => el("li", {}, [
        M.badge(e.decision), ` ${M.when(e.decidedAt)} by ${e.user}`,
        e.cases != null ? `, at ${M.int(e.cases)} cases` : "",
        e.reason ? `. ${M.reasonText(e.reason)}` : "",
        e.note ? `. ${e.note}` : "",
      ]))));
    } catch (error) { M.showError(error); }
  }

  function evidence_(s) {
    M.clear(evidence);
    evidence.append(el("p", {}, [el("strong", { text: s.term }), " ", M.badge(s.labeledStatus), " ", M.badge(s.triageStatus)]));
    if (s.labeledStatus === "labeled" || s.labeledStatus === "negated_only") {
      const reaction = detail.labeledReactions.find(r =>
        r.setId === s.decidingSetId && r.version === s.decidingVersion && r.term === s.term);
      const passage = reaction ? reaction.passage : s.passage;
      evidence.append(el("p", { class: "small muted", text: s.labeledStatus === "labeled"
        ? "Found on the reference label:" : "Mentioned on the reference label only in a negated sentence:" }));
      evidence.append(highlightedPassage(passage, reaction?.startOffset, reaction?.endOffset, s.term));
      evidence.append(el("dl", { class: "facts" }, [
        el("dt", { text: "Label set" }), el("dd", { text: s.decidingSetId ?? "–" }),
        el("dt", { text: "Version" }), el("dd", { text: s.decidingVersion ?? "–" }),
        reaction ? el("dt", { text: "Section" }) : null, reaction ? el("dd", { text: M.sectionName(reaction.loinc) }) : null,
      ]));
    } else if (s.labeledStatus === "unlabeled") {
      evidence.append(el("p", { text: "Not found in the sections searched:" }));
      evidence.append(el("ul", {}, s.sectionsSearched.map(code => el("li", { text: M.sectionName(code) }))));
      if (s.decidingSetId) evidence.append(el("p", { class: "small muted", text: `Reference label ${s.decidingSetId}, version ${s.decidingVersion}` }));
    } else {
      evidence.append(M.empty("No reference label was found for this drug.",
        "The label could not be searched, so this signal is neither on nor off the label."));
    }
  }

  function chart_(s) {
    const rows = detail.countsByQuarter.filter(c => c.term === s.term)
      .map(c => ({ quarter: c.quarter, cases: c.cases, seriousCases: c.seriousCases }));
    barChart(document.getElementById("chart"), rows);
  }

  // trial evidence for the selected reaction (V7); the endpoint answers 404 before it is published, and the panel stays hidden
  async function trials_(s) {
    const panel = document.getElementById("trials");
    const box = M.clear(document.getElementById("trials-body"));
    panel.hidden = true;
    let rows;
    try {
      rows = await M.getJson(`/api/drugs/${encodeURIComponent(rxcui)}/trials?${new URLSearchParams({ term: s.term })}`);
    } catch (e) { return; /* not available */ }
    if (selected !== s || !Array.isArray(rows)) return;
    if (rows.length === 0) {
      box.append(M.empty("Not reported under this exact term in the posted trial results we have.",
        "Trial terms are matched exactly, so a differently worded term is missed."));
    } else {
      box.append(el("ul", { class: "plain" }, rows.map(t => el("li", {}, [
        `${t.affected} of ${t.atRisk} participants affected in ${t.trials} ${t.trials === 1 ? "trial" : "trials"}`,
        t.seriousTrials > 0 ? ` (serious in ${t.seriousTrials})` : "",
        " · example ",
        el("a", { href: t.trialUrl, target: "_blank", rel: "noopener", text: t.exampleNctId }),
      ]))));
    }
    panel.hidden = false;
  }

  function select(s) {
    selected = s;
    for (const b of list.querySelectorAll("button.item")) b.setAttribute("aria-selected", String(b.dataset.term === s.term));
    components_(s);
    evidence_(s);
    chart_(s);
    trials_(s);
    triageStatus.textContent = "";
    history_(s);
    history.replaceState(null, "", `drug.html?${new URLSearchParams({ rxcui, term: s.term })}`);
  }

  for (const button of document.querySelectorAll("#triage-box button[data-decision]")) {
    button.addEventListener("click", async () => {
      if (!selected) return;
      button.disabled = true;
      try {
        const stored = await M.triage(selected.rxcui, selected.term, button.dataset.decision, document.getElementById("note").value);
        if (stored) {
          selected.triageStatus = stored.decision;
          triageStatus.textContent = `Recorded: ${M.statusText(stored.decision)} by ${stored.user}`;
          evidence_(selected);
          history_(selected);
        }
      } catch (e) { M.showError(e); } finally { button.disabled = false; }
    });
  }

  try {
    detail = await M.getJson(`/api/drugs/${encodeURIComponent(rxcui)}`);
  } catch (e) { M.clear(list); M.showError(e); return; }

  document.title = `${detail.drug.name} · MedSignal`;
  document.getElementById("title").textContent = detail.drug.name;
  document.getElementById("subtitle").textContent =
    `${detail.drug.drugClass ?? "No class"} · RxCUI ${detail.drug.rxcui} · ${M.int(detail.signals.length)} signal${detail.signals.length === 1 ? "" : "s"}`;
  M.clear(list);
  if (detail.signals.length === 0) {
    list.append(M.empty("No signals for this drug.", "No reaction is reported for it more often than expected."));
  }
  const item = s => el("button", { type: "button", class: "item", role: "option", "data-term": s.term, onclick: () => select(s) }, [
    el("span", { text: s.term }),
    el("span", {}, [M.badge(s.labeledStatus), " ", el("span", { class: "small muted", text: M.fmt(s.score, 2) })]),
  ]);
  // terms that are not reactions, and signals that look like one source, are listed only on request
  const unranked = s => Boolean(s.category || s.singleSender || s.copyShare);
  const clinical = detail.signals.filter(s => !unranked(s));
  const other = detail.signals.filter(unranked);
  list.append(...clinical.map(item));
  if (other.length > 0) {
    const show = el("button", { type: "button", class: "item", text: `Show ${M.int(other.length)} unranked signal${other.length === 1 ? "" : "s"}`,
      onclick: () => show.replaceWith(...other.map(item)) });
    list.append(show);
    if (other.some(s => s.term === wantedTerm)) show.click();
  }
  const first = detail.signals.find(s => s.term === wantedTerm) || clinical[0] || other[0];
  if (first) select(first);

})();
