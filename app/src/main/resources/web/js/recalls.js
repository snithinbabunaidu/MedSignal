"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("recalls.html");
  const body = document.querySelector("#recalls tbody");
  const toggle = document.getElementById("unresolved");
  const count = document.getElementById("count");

  function row(r) {
    return el("tr", {}, [
      el("td", {}, r.rxcui ? M.drugLink(r.rxcui, null, r.drugName ?? r.rxcui) : el("span", { class: "muted", text: "not resolved" })),
      el("td", {}, r.classification === "Class I" ? M.badge("Class I", "class-i") : r.classification),
      el("td", { text: r.status }),
      el("td", { text: r.reason ?? "–" }),
      el("td", { text: r.productText ?? "–" }),
      el("td", { text: r.firm ?? "–" }),
      el("td", { text: r.initiationDate ?? "–" }),
      el("td", {}, r.sourceUrl ? el("a", { href: r.sourceUrl, target: "_blank", rel: "noopener", text: r.recallNumber }) : r.recallNumber),
    ]);
  }

  async function load() {
    M.clear(body).append(el("tr", {}, el("td", { colspan: 8, class: "muted", text: "Loading…" })));
    try {
      const rows = await M.getJson(toggle.checked ? "/api/recalls?status=open&unresolved=true" : "/api/recalls?status=open");
      M.clear(body);
      if (rows.length === 0) body.append(el("tr", {}, el("td", { colspan: 8, class: "muted", text: "No open recalls." })));
      else body.append(...rows.map(row));
      count.textContent = `${rows.length} open recall${rows.length === 1 ? "" : "s"}`;
    } catch (e) { M.clear(body); M.showError(e); }
  }

  toggle.addEventListener("change", load);
  load();
})();
