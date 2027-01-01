"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("recalls.html");
  const body = document.querySelector("#recalls tbody");
  const toggle = document.getElementById("unresolved");
  const count = document.getElementById("count");
  let loads = 0;

  function row(r) {
    return el("tr", {}, [
      el("td", {}, r.rxcui ? M.drugLink(r.rxcui, null, r.drugName ?? r.rxcui) : el("span", { class: "muted", text: "not resolved" })),
      el("td", {}, M.classBadge(r.classification)),
      el("td", { text: r.status }),
      el("td", { text: r.reason ?? "–" }),
      el("td", { text: r.productText ?? "–" }),
      el("td", { text: r.firm ?? "–" }),
      el("td", { class: "num nowrap", text: r.initiationDate ?? "–" }),
      el("td", { class: "nowrap" }, r.sourceUrl ? el("a", { href: r.sourceUrl, target: "_blank", rel: "noopener", text: r.recallNumber }) : r.recallNumber, el("br"), el("a", { class: "small", href: CaseWords.link(r.recallNumber), text: "Case" })),
    ]);
  }

  /** Why the table is empty: nothing open, or no recall published to this database at all. */
  async function explainEmpty(load) {
    const cell = el("td", { colspan: 8 }, M.empty(toggle.checked ? "No open recalls without a formulary drug." : "No open recalls.",
      toggle.checked ? "Every open recall was matched to a formulary drug." : "No formulary drug has a recall that is still open."));
    body.append(el("tr", {}, cell));
    let overview = null;
    try { overview = await M.getJson("/api/insights/overview"); } catch (e) { return; }
    if (load !== loads || overview.recallsPublished) return;
    M.clear(cell).append(M.empty("No recalls are published in this database.",
      "The recall table is empty, so there is nothing to list. Recalls appear here once the recall step of the pipeline has been published."));
  }

  async function load() {
    const current = ++loads;
    M.clear(body).append(el("tr", {}, el("td", { colspan: 8, class: "muted", text: "Loading…" })));
    try {
      const rows = await M.getJson(toggle.checked ? "/api/recalls?status=open&unresolved=true" : "/api/recalls?status=open");
      if (current !== loads) return;
      M.clear(body);
      if (rows.length === 0) explainEmpty(current);
      else body.append(...rows.map(row));
      count.textContent = `${M.int(rows.length)} open recall${rows.length === 1 ? "" : "s"}`;
    } catch (e) { M.clear(body); M.showError(e); }
  }

  toggle.addEventListener("change", load);
  load();
})();
