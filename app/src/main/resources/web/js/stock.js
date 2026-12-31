"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("stock.html");
  const body = document.querySelector("#stock tbody");
  const more = document.getElementById("stock-more");
  const SHOWN = 500;

  function row(r) {
    return el("tr", {}, [
      el("td", { class: "num nowrap", text: `${r.ndc.slice(0, 5)}-${r.ndc.slice(5, 9)}-${r.ndc.slice(9)}` }),
      el("td", { text: r.description ?? "–" }),
      el("td", { text: r.lot ?? "–" }),
      el("td", { class: "num nowrap", text: r.expiry ?? "–" }),
      el("td", { class: "num", text: r.quantity ?? "–" }),
      el("td", { text: r.location ?? "–" }),
    ]);
  }

  const count = (n, one) => `${M.int(n)} ${one}${n === 1 ? "" : "s"}`;

  function current(kind, upload) {
    const line = document.getElementById(`${kind}-current`);
    if (!upload) { line.textContent = "Nothing uploaded yet."; return; }
    const unmatched = upload.unmatched ? ` ${count(upload.unmatched, "drug name")} not recognised.` : "";
    line.textContent = `In use: ${upload.fileName}, ${count(upload.rows, "line")}, uploaded by ${upload.user} on ${M.when(upload.uploadedAt)} UTC.${unmatched}`;
  }

  async function load() {
    try {
      const site = await M.getJson("/api/site");
      current("stock", site.stock);
      current("formulary", site.formulary);
      const rows = await M.getJson("/api/site/stock");
      M.clear(body);
      if (rows.length === 0) body.append(el("tr", {}, el("td", { colspan: 6 }, M.empty("No stock list.", "Upload the site's stock list to match recalls against it."))));
      else body.append(...rows.slice(0, SHOWN).map(row));
      more.hidden = rows.length <= SHOWN;
      more.textContent = `Showing the first ${M.int(SHOWN)} of ${M.int(rows.length)} lines.`;
    } catch (e) { M.clear(body); M.showError(e); }
  }

  function refused(box, message, lines) {
    M.clear(box).append(el("div", { class: "banner error", role: "alert" }, el("div", {}, [
      el("strong", { text: message }),
      el("ul", {}, (lines || []).map(l => el("li", { text: `Line ${l.line}: ${l.reason}` }))),
    ])));
  }

  /** The request is made here rather than with M.postJson, to show which lines were refused. */
  async function upload(kind, file) {
    const box = document.getElementById(`${kind}-errors`);
    M.clear(box);
    const user = M.currentUser();
    if (!user) { refused(box, "Enter your name at the top right first: it is recorded with each upload."); return false; }
    const response = await fetch(`/api/site/${kind}`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      body: JSON.stringify({ user, fileName: file.name, csv: await file.text() }),
    });
    if (response.ok) return true;
    let detail = null;
    try { detail = await response.json(); } catch (e) { detail = null; }
    refused(box, detail && detail.error ? detail.error : `HTTP ${response.status}`, detail && detail.lines);
    return false;
  }

  for (const kind of ["stock", "formulary"]) {
    const form = document.getElementById(`${kind}-form`);
    form.addEventListener("submit", async event => {
      event.preventDefault();
      const button = form.querySelector("button");
      button.disabled = true;
      try {
        if (await upload(kind, document.getElementById(`${kind}-file`).files[0])) { form.reset(); await load(); }
      } catch (e) { M.showError(e); } finally { button.disabled = false; }
    });
  }

  load();
})();
