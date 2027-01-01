"use strict";
(() => {
  const M = MedSignal, R = Report, { el } = M;
  M.header("reports.html");
  const number = (new URLSearchParams(location.search).get("recall") || "").trim();
  const box = document.getElementById("document");
  const print = R.printButton();

  const ndc = c => c.length === 11 ? `${c.slice(0, 5)}-${c.slice(5, 9)}-${c.slice(9)}`
    : c.length === 9 ? `${c.slice(0, 5)}-${c.slice(5)}` : c;

  const facts = pairs => el("dl", { class: "record" },
    pairs.flatMap(([name, v]) => [el("dt", { text: name }), el("dd", {}, v instanceof Node ? v : R.value(v))]));

  function product(d) {
    const r = d.recall;
    const lots = [r.allLots ? "The recall says all lots." : r.lotRange ? "The recall gives a range of lots; the list shows its ends." : "", r.lots.join(", ")]
      .filter(Boolean).join(" ");
    return R.section("The recall", [
      d.published ? null : R.note("The FDA notice for this number is not in MedSignal's data. Only what was recorded here is shown."),
      facts([
        ["Product", r.productText],
        ["Class", r.classification],
        ["Reason", r.reason],
        ["Firm", r.firm],
        ["FDA status", r.status],
        ["Firm started recall", r.initiationDate],
        ["FDA report date", r.reportDate],
        ["FDA terminated", r.terminationDate],
        ["NDCs read", r.ndcs.map(ndc).join(", ")],
        ["Lots read", lots],
        ["Code text", r.codeText],
        ["FDA record", r.sourceUrl ? el("a", { href: r.sourceUrl, target: "_blank", rel: "noopener", text: r.sourceUrl }) : null],
      ]),
      R.note("NDCs and lots are read from the recall's text and can be incomplete."),
    ]);
  }

  function render(d) {
    const context = `Recall ${d.recall.recallNumber} · ${d.stamp.siteName}`;
    const table = (columns, rows) => R.table(context, columns, rows);
    const optional = (columns, rows, missing) => rows.length ? table(columns, rows) : el("p", {}, el("span", { class: "missing", text: missing }));

    const finding = d.finding
      ? [
        el("p", {}, [el("strong", { text: "What MedSignal found: " }), d.finding.why]),
        d.finding.evidence ? el("p", { class: "quote small" }, [
          `From the recall's ${d.finding.evidence.field === "product_description" ? "product text" : "code text"}: “`, d.finding.evidence.before, el("mark", { text: d.finding.evidence.found }), d.finding.evidence.after, "”",
        ]) : null,
        R.note("This is MedSignal's match as of when this page was made."),
      ]
      : [el("p", {}, [el("strong", { text: "What MedSignal found: " }), el("span", { class: "missing", text: "Not recorded" })])];

    const units = optional(
      ["Unit", "State", "Quantity removed", "Confirmed or cancelled by", "When", "Asked by, when", "Due", "Note"],
      d.units.map(u => [
        u.unit,
        el("span", {}, [u.status, u.flag ? el("span", { class: "flag", text: ` · ${u.flag}` }) : null]),
        R.value(u.quantity),
        R.value(u.by),
        R.value(u.at),
        `${u.askedBy}, ${u.askedAt}`,
        R.value(u.dueAt),
        u.note || "",
      ]),
      d.unitsNote || "Not recorded");

    M.clear(box).append(
      R.head(`Recall record ${d.recall.recallNumber}`, d.stamp, "How this site handled the recall, as recorded in MedSignal. No patient data."),
      product(d),
      R.section("How it was handled", [table(["Step", "Recorded", "Detail"],
        d.milestones.map(m => [m.label, R.value(m.value), m.detail || ""]))]),
      R.section("Assessment and evidence", [
        optional(["Assessment", "By", "When", "Note"], d.assessments.map(a => [a.value, a.user, a.at, a.note || ""]), "Not recorded: no assessment was made."),
        ...finding,
      ]),
      R.section("Purchases that matched", [
        d.purchases.length ? table(["Purchase", "NDC", "Lot", "Bought", "Supplier", "Why"],
          d.purchases.map(p => [p.label, p.ndc ? ndc(p.ndc) : R.value(null), R.value(p.lot), R.value(p.purchasedOn), R.value(p.supplier), p.why])) : null,
        R.note(d.purchasesNote),
      ]),
      R.section("Pulls by unit", [
        units,
        d.quantityTotal === null ? null : R.note(`Total recorded as removed: ${d.quantityTotal}. A quantity of 0 means the unit looked and found none.`),
      ]),
      R.section("Case steps", [optional(["Step", "By", "When", "Note"], d.steps.map(s => [s.step, s.user, s.at, s.note || ""]), "Not recorded: no case step.")]),
      R.section("Package checks of this recall", [
        d.checks.length ? R.note("The answer shown is the answer of the whole check.") : null,
        d.checks.length ? table(["When", "By", "Checked", "Answer"], d.checks.map(c => [c.at, R.value(c.user), R.value(c.what), R.value(c.answer)])) : null,
        d.checksNote ? el("p", {}, el("span", { class: "missing", text: d.checksNote })) : null,
      ]),
      R.section("Full timeline", [optional(["When", "What happened", "By", "Unit", "Qty", "Note"],
        d.timeline.map(e => [e.at, e.step, e.user || (e.source === "alert" ? "MedSignal" : ""), e.unit || "", e.quantity === null ? "" : String(e.quantity), e.note || ""]),
        "Not recorded: nothing has been recorded for this recall.")]),
      R.signOff());
  }

  async function load() {
    if (!number) {
      M.clear(box).append(M.empty("No recall chosen", "Choose one on the Reports page.", el("a", { href: "reports.html", text: "Go to Reports" })));
      return;
    }
    const path = `/api/reports/recall/${encodeURIComponent(number)}`;
    try {
      const d = await M.getJson(path);
      render(d);
      document.title = `Recall record ${d.recall.recallNumber} · MedSignal`;
      const csv = document.getElementById("csv");
      csv.href = `${path}?format=csv`;
      csv.hidden = false;
      const link = document.getElementById("case-link");
      link.href = `case.html?${new URLSearchParams({ recall: number })}`;
      link.hidden = false;
      print.disabled = false;
    } catch (e) {
      print.disabled = true;
      R.failed(box, e, load);
    }
  }

  load();
})();
