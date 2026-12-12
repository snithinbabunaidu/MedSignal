"use strict";
(async () => {
  const M = MedSignal, { el } = M;
  M.header("insights.html");
  document.getElementById("disclaimer").append(M.disclaimer());

  const css = name => getComputedStyle(document.documentElement).getPropertyValue(name).trim();
  const SERIES = [css("--series-1"), css("--series-2"), css("--series-3")];
  const LABELED = [
    ["unlabeled", css("--bad-fill"), false],
    ["negated_only", css("--warn-fill"), true],
    ["labeled", css("--ok-fill"), false],
    ["no_label", css("--neutral-fill"), true],
  ];
  const TRIAGE = [
    ["open", css("--neutral-fill")],
    ["review", css("--series-3")],
    ["escalate", css("--bad-fill")],
    ["dismiss", css("--plum")],
  ];

  /** The body and the actions area of one panel. */
  function panel(id) {
    const section = document.getElementById(id);
    return { body: M.clear(section.querySelector(".body")), actions: section.querySelector(".actions") };
  }

  /** Runs one panel's loader; a failure shows in that panel and leaves the others alone. */
  async function fill(id, loader) {
    try { await loader(panel(id)); } catch (e) {
      panel(id).body.append(M.empty("This panel could not be loaded.", e && e.message ? e.message : String(e)));
    }
  }

  /** Puts a chart and its table view into a panel, with the button that swaps them. */
  function withTable(p, chart, table) {
    p.body.append(chart, table);
    if (p.actions) M.clear(p.actions).append(Charts.viewToggle(chart, table));
  }

  const drugHref = (rxcui, term) => {
    const query = new URLSearchParams({ rxcui });
    if (term) query.set("term", term);
    return `drug.html?${query}`;
  };

  // ---------- the overview: tiles, label status, triage, flags, recalls, coverage, pipeline ----------

  let overview;
  try {
    overview = await M.getJson("/api/insights/overview");
  } catch (e) {
    for (const body of document.querySelectorAll(".panel .body")) M.clear(body);
    M.showError(e);
    return;
  }
  const health = await M.getJson("/api/health").catch(() => null);
  M.clear(document.getElementById("tiles")).append(...Summary.tiles(overview, health, true));

  fill("p-labeled", p => {
    if (overview.signals === 0) { p.body.append(M.empty("No signals are published.", "The signal table is empty.")); return; }
    if (!Summary.labelsRead(overview)) {
      p.body.append(M.empty("No signal has been compared with a drug label in this database.",
        `All ${M.int(overview.signals)} signals have the status "No reference label". The split between on the label, not on the label and only negated appears once the label-reading step of the pipeline has been published.`));
      return;
    }
    p.body.append(...Charts.segments(LABELED.map(([status, color, darkText]) =>
      ({ name: M.statusText(status), value: Summary.count(overview.labeled, status), color, darkText }))));
  });

  fill("p-triage", p => {
    if (overview.signals === 0) { p.body.append(M.empty("No signals are published.", "There is nothing to triage yet.")); return; }
    const open = Summary.count(overview.triage, "open");
    p.body.append(...Charts.segments(TRIAGE.map(([status, color]) =>
      ({ name: M.statusText(status), value: Summary.count(overview.triage, status), color })), { thin: true }));
    if (open === overview.signals) {
      p.body.append(el("p", { class: "foot-note", text: "No triage decision has been recorded yet. Use Review, Escalate or Dismiss on the Signals page or a drug page." }));
    }
  });

  fill("p-flags", p => {
    if (overview.signals === 0) { p.body.append(M.empty("No signals are published.", "The signal table is empty.")); return; }
    p.body.append(
      Charts.meter("Spike: reports rose sharply in one quarter", overview.spikeFlagged, overview.signals),
      Charts.meter("Indication: the reaction may be the condition treated", overview.indicationFlagged, overview.signals));
  });

  fill("p-recalls", p => {
    if (!overview.recallsPublished) {
      p.body.append(M.empty("No recalls are published in this database.",
        "The recall table is empty. Open recalls are counted here once the recall step of the pipeline has been published."));
      return;
    }
    if (overview.openRecalls.length === 0) {
      p.body.append(M.empty("No open recalls of formulary drugs.", `${M.int(overview.recallsPublished)} recalls are published; none of a formulary drug is still open.`));
      return;
    }
    p.body.append(Charts.hbars(overview.openRecalls.map(r => ({ name: r.classification, value: r.recalls }))));
    p.body.append(el("p", { class: "foot-note", text: `${M.int(overview.recallsPublished)} recalls are published in all, open and closed, with and without a formulary drug.` }));
  });

  fill("p-coverage", p => {
    const rates = overview.exposure, trials = overview.trials;
    if (rates) {
      const years = rates.firstYear === null ? "" : rates.firstYear === rates.lastYear ? ` (${rates.firstYear})` : ` (${rates.firstYear} to ${rates.lastYear})`;
      p.body.append(Charts.meter(`Signals with reports per 100,000 Part D claims${years}`, rates.withRate, overview.signals));
    } else {
      p.body.append(M.empty("Reporting rates are not published in this database.", "The rate per 100,000 Medicare Part D claims comes from an optional pipeline stage."));
    }
    if (trials) {
      p.body.append(Charts.meter("Signals with posted trial results under the same term", trials.signalsWithEvidence, overview.signals));
      p.body.append(el("p", { class: "foot-note", text: `${M.int(trials.pairs)} drug and reaction pairs from posted trial results, for ${M.int(trials.drugs)} drugs. Terms are matched exactly, so a differently worded term is missed.` }));
    } else {
      p.body.append(el("div", { style: "margin-top:12px" }, M.empty("Trial evidence is not published in this database.", "Posted clinical trial results come from an optional pipeline stage.")));
    }
  });

  fill("p-pipeline", p => {
    if (!health) { p.body.append(M.empty("Pipeline health could not be read.", "Open the Pipeline health page for the detail.")); return; }
    if (health.metrics.length === 0) { p.body.append(M.empty("No pipeline run recorded yet.", "Each stage writes its row counts here when it runs.")); return; }
    const failed = health.checks.filter(c => c.status === "fail").length;
    const passed = health.checks.filter(c => c.status === "pass").length;
    const faers = Summary.metric(health, "raw.faers");
    const fact = (name, value) => el("li", {}, [el("span", { text: name }), el("strong", {}, value)]);
    p.body.append(el("ul", { class: "health-line" }, [
      fact("Stages with a recorded run", M.int(health.metrics.length)),
      fact("Last run", M.when(Summary.lastRun(health))),
      fact("Data checks", health.checks.length === 0 ? M.badge("none published", "skipped")
        : failed > 0 ? M.badge(`${failed} of ${health.checks.length} failed`, "fail") : M.badge(`${passed} of ${health.checks.length} passed`, "pass")),
      faers && faers.rowsOut !== null ? fact("FAERS rows read (raw.faers)", M.int(faers.rowsOut)) : null,
      fact("Extraction scores", health.extractionScores.length === 0 ? "none yet" : `${health.extractionScores.length} version${health.extractionScores.length === 1 ? "" : "s"} scored`),
    ]));
  });

  // ---------- the panels with their own request ----------

  const flagged = fill("p-flagged", async p => {
    const rows = await M.getJson("/api/insights/first-flagged");
    if (rows.length === 0) { p.body.append(M.empty("No signal has a first-flagged quarter.", "The quarter is filled when the signal history is built.")); return; }
    const rest = Math.max(0, ...rows.slice(1).map(r => r.signals));
    const startHeavy = rows.length > 2 && rows[0].signals >= 2 * rest;
    const chart = el("div", {});
    const table = Charts.dataTable([["Quarter"], ["Signals first flagged", true]], rows.map(r => [r.quarter, M.int(r.signals)]));
    withTable(p, chart, table);
    Charts.columns(chart, rows.map(r => ({ label: r.quarter, value: r.signals })), {
      description: `Signals first flagged per quarter, ${rows[0].quarter} to ${rows[rows.length - 1].quarter}`,
      valueName: "signals first flagged", context: i => startHeavy && i === 0,
    });
    const newest = rows[rows.length - 1];
    p.body.append(el("p", { class: "foot-note", text:
      `${M.int(newest.signals)} ${newest.signals === 1 ? "signal was" : "signals were"} first flagged in ${newest.quarter}, the newest quarter.` +
      (startHeavy ? ` ${rows[0].quarter} (gray) is the earliest quarter in the history, so signals that were already present at the start are counted there.` : "") }));
  });

  const classes = fill("p-classes", async p => {
    const rows = await M.getJson("/api/insights/classes");
    if (rows.length === 0) { p.body.append(M.empty("No drugs are published.", "The drug table is empty.")); return; }
    const perDrug = c => (c.drugs > 0 ? c.signals / c.drugs : 0);
    const chart = Charts.hbars(rows.map(c => ({
      name: c.drugClass ?? "No class", value: c.signals,
      sub: `${M.int(c.drugs)} drug${c.drugs === 1 ? "" : "s"} · ${M.int(Math.round(perDrug(c)))} per drug`,
    })));
    const table = Charts.dataTable(
      [["Class"], ["Drugs", true], ["Signals", true], ["Signals per drug", true], ["Not on the label", true], ["Open", true], ["Spike flag", true]],
      rows.map(c => [c.drugClass ?? "No class", M.int(c.drugs), M.int(c.signals), M.fmt(perDrug(c), 1), M.int(c.unlabeled), M.int(c.open), M.int(c.spikeFlagged)]));
    withTable(p, chart, table);
  });

  const drugs = fill("p-drugs", async p => {
    const rows = await M.getJson("/api/insights/drugs?limit=10");
    if (rows.length === 0) { p.body.append(M.empty("No drug has a signal.", "The signal table is empty.")); return; }
    const chart = Charts.hbars(rows.map(d => ({ name: d.name, sub: d.drugClass ?? "No class", href: drugHref(d.rxcui), value: d.signals })));
    const table = Charts.dataTable([["Drug"], ["Class"], ["Signals", true], ["Not on the label", true], ["Highest score", true]],
      rows.map(d => [M.drugLink(d.rxcui, null, d.name), d.drugClass ?? "–", M.int(d.signals), M.int(d.unlabeled), M.fmt(d.topScore, 2)]));
    withTable(p, chart, table);
  });

  const reactions = fill("p-reactions", async p => {
    const rows = await M.getJson("/api/insights/reactions?limit=10");
    if (rows.length === 0) { p.body.append(M.empty("No reactions are signalled.", "The signal table is empty.")); return; }
    const chart = Charts.hbars(rows.map(r => ({ name: r.term, sub: `${M.int(r.cases)} cases`, value: r.drugs })),
      { format: v => `${M.int(v)} drug${v === 1 ? "" : "s"}` });
    const table = Charts.dataTable([["Reaction"], ["Drugs", true], ["Cases", true]], rows.map(r => [r.term, M.int(r.drugs), M.int(r.cases)]));
    withTable(p, chart, table);
  });

  const serious = fill("p-serious", async p => {
    const bands = await M.getJson("/api/insights/seriousness");
    const total = bands.reduce((sum, b) => sum + b.signals, 0);
    if (total === 0) { p.body.append(M.empty("No signal has a share of serious reports.", "The signal table is empty.")); return; }
    const name = b => `${b.fromPercent}–${b.toPercent}%`;
    const chart = el("div", {});
    const table = Charts.dataTable([["Share of serious reports"], ["Signals", true]], bands.map(b => [name(b), M.int(b.signals)]));
    withTable(p, chart, table);
    Charts.columns(chart, bands.map(b => ({ label: name(b), value: b.signals })),
      { description: "Signals by share of serious reports, in ten bands", valueName: "signals", labelGap: 58 });
    const top = bands[bands.length - 1];
    p.body.append(el("p", { class: "foot-note", text:
      `${M.int(top.signals)} of ${M.int(total)} signals (${(top.signals / total * 100).toFixed(1)}%) have ${top.fromPercent}% or more serious reports. FAERS receives mostly serious reports, so a high share is usual.` }));
  });

  const signalTable = (rows, extra) => el("div", { class: "table-wrap" }, el("table", { class: "compact" }, [
    el("thead", {}, el("tr", {}, [
      el("th", { scope: "col", text: "Drug" }), el("th", { scope: "col", text: "Reaction" }),
      el("th", { scope: "col", class: "num", text: "Cases" }), el("th", { scope: "col", class: "num", text: extra.head }),
      el("th", { scope: "col", class: "num", text: "Score" }), el("th", { scope: "col", text: extra.lastHead }),
    ])),
    el("tbody", {}, rows.map(r => el("tr", {}, [
      el("td", {}, M.drugLink(r.signal.rxcui, r.signal.term, r.drugName)),
      el("td", { class: "term" }, M.drugLink(r.signal.rxcui, r.signal.term, r.signal.term)),
      el("td", { class: "num", text: M.int(r.signal.a) }),
      el("td", { class: "num nowrap" }, extra.cell(r.signal)),
      el("td", { class: "num", text: M.fmt(r.signal.score, 2) }),
      el("td", {}, extra.last(r.signal)),
    ]))),
  ]));

  const strongest = fill("p-strongest", async p => {
    const rows = await M.getJson("/api/signals?limit=10");
    if (rows.length === 0) { p.body.append(M.empty("No signals are published.", "The signal table is empty.")); return; }
    p.body.append(signalTable(rows, {
      head: "Serious", lastHead: "Label",
      cell: s => [el("span", { class: "meter", "aria-hidden": "true" }, el("span", { style: `width:${Math.round((s.seriousShare ?? 0) * 100)}%` })), M.percent(s.seriousShare)],
      last: s => M.badge(s.labeledStatus),
    }));
  });

  const growing = fill("p-growing", async p => {
    const rows = await M.getJson("/api/insights/growing?limit=10");
    if (rows.length === 0) { p.body.append(M.empty("No signal has at least 50 cases.", "Growth is only ranked among signals with enough cases to compare.")); return; }
    p.body.append(signalTable(rows, {
      head: "Growth", lastHead: "Flags",
      cell: s => M.fmt(s.growth4q, 2),
      last: s => [s.spikeFlag ? el("span", { class: "flag", title: "Reports rose sharply in one quarter", text: "spike" }) : null,
        s.indicationFlag ? el("span", { class: "flag", title: "The reaction may be the condition treated", text: "indication" }) : null,
        !s.spikeFlag && !s.indicationFlag ? el("span", { class: "muted", text: "–" }) : null],
    }));
    p.body.append(el("p", { class: "foot-note", text: "Growth: cases in the last four quarters minus cases in the four before, divided by the cases in the four before. 1.00 means the cases doubled." }));
  });

  await Promise.all([flagged, classes, drugs, reactions, serious, strongest, growing]);

  // the slowest request goes last so that it does not hold up the rest
  await fill("p-quarters", async p => {
    const rows = await M.getJson("/api/insights/quarters");
    if (rows.length === 0) { p.body.append(M.empty("No cases by quarter are published.", "The quarterly counts table is empty.")); return; }
    const series = [
      { name: "All cases", color: SERIES[0], values: rows.map(r => r.cases) },
      { name: "Serious cases", color: SERIES[1], values: rows.map(r => r.seriousCases) },
      { name: "Deaths", color: SERIES[2], values: rows.map(r => r.deathCases) },
    ];
    const chart = el("div", {}, Charts.lineLegend(series));
    const plot = el("div", {});
    chart.append(plot);
    const table = Charts.dataTable([["Quarter"], ["All cases", true], ["Serious cases", true], ["Deaths", true]],
      rows.slice().reverse().map(r => [r.quarter, M.int(r.cases), M.int(r.seriousCases), M.int(r.deathCases)]));
    withTable(p, chart, table);
    Charts.lines(plot, rows.map(r => r.quarter), series,
      { description: `Cases behind the signals per quarter, ${rows[0].quarter} to ${rows[rows.length - 1].quarter}` });
    const newest = rows[rows.length - 1];
    p.body.append(el("p", { class: "foot-note", text:
      `${M.int(rows.length)} quarters from ${rows[0].quarter} to ${newest.quarter}. In ${newest.quarter}: ${M.int(newest.cases)} cases, ${M.int(newest.seriousCases)} serious, ${M.int(newest.deathCases)} with a death.` }));
  });
})();
