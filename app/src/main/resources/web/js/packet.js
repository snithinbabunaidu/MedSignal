"use strict";
(() => {
  const M = MedSignal, R = Report, { el } = M;
  M.header("reports.html");
  const box = document.getElementById("document");
  const month = document.getElementById("month");
  const print = R.printButton();
  let asked = new URLSearchParams(location.search).get("month") || "";
  let latest = 0;

  function stored(key) {
    try { return localStorage.getItem(key) || ""; } catch (e) { return ""; }
  }

  function comment(monthKey, part, title) {
    const key = `medsignal.packet.comment.${monthKey}.${part}`;
    const id = `comment-${part}`;
    const area = el("textarea", { id, rows: "3" });
    const shown = el("div", { class: "comment-print" });
    const warning = el("p", { class: "small", role: "alert" });
    area.value = shown.textContent = stored(key);
    area.addEventListener("input", () => {
      shown.textContent = area.value;
      try {
        if (area.value) localStorage.setItem(key, area.value);
        else localStorage.removeItem(key);
        warning.textContent = "";
      } catch (e) { warning.textContent = "This browser could not keep the comment. Print before you leave the page."; }
    });
    return el("div", { class: "comment" }, [el("label", { for: id, class: "no-print", text: `Comment: ${title}` }), area, warning, shown]);
  }

  function render(p) {
    const context = `Safety packet ${p.monthName} · ${p.stamp.siteName}`;
    const table = (columns, rows) => R.table(context, columns, rows);
    const section = (part, title, children) => R.section(title, [...children, comment(p.month, part, title)]);

    const figures = el("ul", { class: "figures" }, p.figures.map(f => el("li", {}, [
      el("span", { text: f.label }), el("strong", {}, R.value(f.value === "Not recorded" ? null : f.value)),
      el("span", { class: "define", text: f.definition }),
    ])));

    const recalls = p.recalls.length
      ? table(["Recall", "Class, firm, product", "First raised", "Assessment", "Acknowledged after", "Closed"],
        p.recalls.map(r => [
          el("span", {}, [
            el("a", { href: `report-recall.html?${new URLSearchParams({ recall: r.recallNumber })}`, text: r.recallNumber }),
            r.isNew ? " (new)" : "",
          ]),
          [r.classification, r.firm, r.product].filter(Boolean).join(" · ") || "Not recorded",
          r.firstSeen,
          R.value(r.assessment),
          R.value(r.acknowledgedAfter),
          r.open ? el("strong", { text: "Open" }) : R.value(r.closedAt),
        ]))
      : el("p", { text: "No person is recorded as acting on a recall in this month." });

    const overdue = p.overdue.length
      ? table(["Recall", "Class and firm", "What is overdue", "Was due"],
        p.overdue.map(o => [o.recallNumber, [o.classification, o.firm].filter(Boolean).join(" · ") || "Not recorded", o.what, o.due]))
      : el("p", { text: "Nothing is recorded as overdue. Only alerts and pulls with a due time can be overdue." });

    const shortages = [
      p.shortages.items.length ? table(["Drug", "Status", "Availability", "Formulary line", "Packages", "Updated"],
        p.shortages.items.map(s => [s.name, R.value(s.status), R.value(s.availability), s.formulary.join(", "), String(s.packages), R.value(s.updated)])) : null,
      R.note(p.shortages.note),
    ];

    const more = total => total > 0 ? R.note(`${total} recorded in the month.`) : null;
    const labels = p.labels ? section("labels", "Label changes", [
      p.labels.items.length ? table(["Recorded", "Drug", "Label version"],
        p.labels.items.map(l => [l.date, R.value(l.drug), `${l.from ?? "?"} to ${l.to ?? "?"}`]))
        : el("p", { text: "No label change was recorded in this month." }),
      more(p.labels.total),
      p.labels.total > p.labels.items.length ? R.note(`The first ${p.labels.items.length} are listed.`) : null,
    ]) : null;

    const signals = p.signals ? section("signals", "New signals", [
      el("p", {}, el("strong", { text: p.signals.note })),
      p.signals.items.length ? table(["First seen", "Drug", "Reaction", "Reports"],
        p.signals.items.map(s => [s.date, s.drug, s.reaction, R.value(s.reports)]))
        : el("p", { text: "No new signal was recorded in this month." }),
      more(p.signals.total),
      p.signals.total > p.signals.items.length ? R.note(`The ${p.signals.items.length} ranked highest are listed.`) : null,
    ]) : null;

    // the gap between what matches and what a person assessed goes first
    const gap = p.gap.length ? section("gap", "Match your purchases, not yet assessed", [
      table(["Recall", "Class", "Firm", "Product"], p.gap.map(g => [
        el("a", { href: `report-recall.html?${new URLSearchParams({ recall: g.recallNumber })}`, text: g.recallNumber }),
        g.classification, R.value(g.firm), R.value(g.product),
      ])),
      R.note("MedSignal matched these to loaded purchases. No person has recorded an assessment. As of when this page was made."),
    ]) : null;

    M.clear(box).append(...[
      R.head(`Medication safety packet, ${p.monthName}`, p.stamp, `For the medication safety / P&T committee. Covers ${p.period}.`),
      gap,
      section("summary", "Summary", [
        el("p", {}, el("strong", { text: p.summary })),
        figures,
        ...p.grouped.map(text => el("p", { text })),
      ]),
      section("recalls", "Recalls handled", [recalls]),
      section("overdue", "Overdue", [overdue]),
      section("shortages", "Current shortages that touch the formulary", shortages),
      ...[labels, signals].filter(Boolean),
      R.signOff(),
    ].filter(Boolean));
  }

  async function load() {
    const turn = ++latest;
    print.disabled = true;
    M.clear(box).append(el("p", { class: "muted", text: "Loading the packet…" }));
    try {
      const p = await M.getJson(`/api/reports/packet${asked ? `?${new URLSearchParams({ month: asked })}` : ""}`);
      if (turn !== latest) return;
      month.value = asked = p.month;
      document.title = `Safety packet ${p.monthName} · MedSignal`;
      render(p);
      print.disabled = false;
    } catch (e) {
      if (turn === latest) R.failed(box, e, load);
    }
  }

  month.value = asked;
  month.addEventListener("change", () => {
    if (!month.value) return;
    asked = month.value;
    history.replaceState(null, "", `packet.html?${new URLSearchParams({ month: asked })}`);
    load();
  });
  load();
})();
