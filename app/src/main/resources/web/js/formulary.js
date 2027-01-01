"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("formulary.html");
  const body = document.querySelector("#formulary tbody");
  const more = document.getElementById("formulary-more");
  const line = document.getElementById("formulary-current");
  const box = document.getElementById("formulary-errors");
  const form = document.getElementById("formulary-form");
  const SHOWN = 500;

  const count = (n, one) => `${M.int(n)} ${one}${n === 1 ? "" : "s"}`;
  const dashed = ndc => ndc ? `${ndc.slice(0, 5)}-${ndc.slice(5, 9)}-${ndc.slice(9)}` : "–";

  function row(r) {
    return el("tr", {}, [
      el("td", { text: r.name ?? "–" }),
      el("td", { class: "num nowrap", text: dashed(r.ndc) }),
      el("td", { class: "num", text: r.rxcui ?? "–" }),
    ]);
  }

  let inUse = null;

  function current(upload) {
    inUse = upload;
    M.clear(line);
    if (!upload) { line.textContent = "Nothing uploaded yet."; return; }
    const unmatched = upload.unmatched ? ` ${count(upload.unmatched, "drug name")} not recognised: they are only looked for as written in recall texts, so check the spelling.` : "";
    line.append(`In use: ${upload.fileName}, ${count(upload.rows, "line")}, uploaded by ${upload.user} `, M.ago(upload.uploadedAt), `.${unmatched}`);
  }

  async function load() {
    try {
      const site = await M.getJson("/api/site");
      current(site.formulary);
      const rows = await M.getJson("/api/site/formulary");
      M.clear(body);
      if (rows.length === 0) body.append(el("tr", {}, el("td", { colspan: 3 }, M.empty("No formulary.", "Upload one to see the recalls of your own drugs on the Recalls page."))));
      else body.append(...rows.slice(0, SHOWN).map(row));
      more.hidden = rows.length <= SHOWN;
      more.textContent = `Showing the first ${M.int(SHOWN)} of ${M.int(rows.length)} lines.`;
    } catch (e) {
      M.clear(body).append(el("tr", {}, el("td", { colspan: 3, text: "The formulary could not be loaded." })));
      line.textContent = "";
      M.showError(e);
    }
  }

  function refused(message, lines) {
    M.clear(box).append(el("div", { class: "banner error", role: "alert" }, el("div", {}, [
      el("strong", { text: message }),
      el("ul", {}, (lines || []).map(l => el("li", { text: `Line ${l.line}: ${l.reason}` }))),
    ])));
  }

  async function upload(file) {
    M.clear(box);
    if (inUse && !(await M.confirm({
      title: "Replace the formulary?",
      text: `${file.name} replaces ${inUse.fileName} (${count(inUse.rows, "line")}). Drugs left out are no longer watched.`,
      confirmLabel: "Replace",
    }))) return false;
    await M.me();
    try {
      await M.postJson("/api/site/formulary", { user: M.currentUser(), fileName: file.name, csv: await file.text() });
      return true;
    } catch (e) {
      // a refused file comes back with the lines that are wrong
      refused(e.body && e.body.lines ? e.body.error : M.errorText(e), e.body && e.body.lines);
      return false;
    }
  }

  form.addEventListener("submit", async event => {
    event.preventDefault();
    const button = form.querySelector("button");
    button.disabled = true;
    try {
      if (await upload(document.getElementById("formulary-file").files[0])) {
        form.reset();
        M.toast("Formulary uploaded.");
        await load();
      }
    } catch (e) { M.showError(e); } finally { button.disabled = false; }
  });

  M.me().then(() => { document.getElementById("viewer-note").hidden = M.can("pharmacist"); }).catch(() => {});
  load();
})();
