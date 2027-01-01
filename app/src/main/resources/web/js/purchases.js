"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("purchases.html");
  const byId = id => document.getElementById(id);
  const input = byId("file");
  const drop = byId("drop");
  const preview = byId("preview");
  const confirm = byId("confirm");
  const message = byId("message");
  const MAX = 20 * 1000 * 1000;

  const TEMPLATE = "NDC,Description,Lot,Invoice Date,Quantity,Supplier,Invoice Number\r\n" +
    "00000-0000-00,EXAMPLE DRUG TAB 10MG (replace this line),LOT123,2026-01-31,1,Example Wholesaler,INV-1\r\n";
  const FIELDS = { ndc: "NDC", name: "Description", lot: "Lot", date: "Purchase date", quantity: "Quantity", supplier: "Supplier", invoice: "Invoice number" };

  let chosen = null;
  let reads = 0;

  const count = (n, one) => `${M.int(n)} ${one}${n === 1 ? "" : "s"}`;
  const dashed = ndc => ndc ? `${ndc.slice(0, 5)}-${ndc.slice(5, 9)}-${ndc.slice(9)}` : "–";

  function say(kind, text) {
    M.clear(message);
    if (text) message.append(el("div", { class: `banner ${kind}`, role: kind === "error" ? "alert" : "status", text }));
  }

  function previewRow(r) {
    return el("tr", {}, [
      el("td", { class: "num", text: r.line }),
      el("td", { class: "num nowrap", text: dashed(r.ndc) }),
      el("td", { text: r.name ?? "–" }),
      el("td", { text: r.lot ?? "–" }),
      el("td", { class: "num nowrap", text: r.purchasedOn ?? "–" }),
      el("td", { class: "num", text: r.quantity ?? "–" }),
      el("td", { text: r.supplier ?? "–" }),
    ]);
  }

  function show(p) {
    preview.hidden = false;
    const notes = [`${count(p.lines, "line")} in ${p.fileName}.`];
    if (p.ok) {
      notes.push(`${count(p.lines - p.alreadyStored, "new line")}, ${M.int(p.alreadyStored)} already on file.`);
      if (p.oldLines) notes.push(`${count(p.oldLines, "line")} dated before ${p.cutoff}: kept, but too old to raise a match.`);
      if (p.undatedLines) notes.push(`${count(p.undatedLines, "line")} without a date: treated as recent.`);
    }
    byId("preview-counts").textContent = notes.join(" ");
    const errors = M.clear(byId("preview-errors"));
    if (!p.ok) {
      errors.append(el("div", { class: "banner error", role: "alert" }, el("div", {}, [
        el("strong", { text: "Nothing can be added until these are fixed. Correct the file and choose it again." }),
        el("ul", {}, p.errors.map(e => el("li", { text: `Line ${e.line}: ${e.reason}` }))),
        p.errorCount > p.errors.length ? el("p", { text: `and ${M.int(p.errorCount - p.errors.length)} more lines.` }) : null,
      ])));
    }
    M.clear(byId("mapping")).append(...p.mapping.map(m => el("li", {}, [el("strong", { text: `${FIELDS[m.field] ?? m.field}: ` }), `column “${m.column}”`])));
    byId("ignored").textContent = p.ignored.length ? `Columns not used: ${p.ignored.join(", ")}.` : "";
    const body = document.querySelector("#preview-rows tbody");
    M.clear(body).append(...p.rows.map(previewRow));
    if (p.rows.length === 0) body.append(el("tr", {}, el("td", { colspan: 7, class: "muted", text: "No line could be read." })));
    confirm.disabled = !p.ok;
  }

  function reset() {
    chosen = null;
    reads++;
    preview.hidden = true;
    input.value = "";
  }

  async function choose(file) {
    reset();
    if (!file) return;
    if (file.size > MAX) { say("error", "The file is larger than 20 MB. Export a shorter period."); return; }
    const current = reads;
    say("note", `Reading ${file.name}…`);
    try {
      const request = { user: M.currentUser(), fileName: file.name, csv: await file.text() };
      const result = await M.postJson("/api/purchases/preview", request);
      if (current !== reads) return;
      chosen = request;
      say("note", "");
      show(result);
      byId("preview-title").scrollIntoView({ block: "nearest" });
    } catch (e) {
      if (current === reads) say("error", `The file could not be checked. ${e.message} Choose it again to retry.`);
    }
  }

  async function store() {
    if (!chosen) return;
    if (!M.currentUser()) { say("error", "Enter your name at the top right first: it is recorded with each upload."); return; }
    confirm.disabled = true;
    say("note", "Adding the lines…");
    try {
      const done = await M.postJson("/api/purchases", { ...chosen, user: M.currentUser() });
      reset();
      say("note", `${count(done.added, "line")} added, ${M.int(done.duplicates)} already on file. Open Recalls to see what concerns you.`);
      await history();
    } catch (e) {
      say("error", `Nothing was added. ${e.message}`);
      confirm.disabled = false;
    }
  }

  async function history() {
    const line = byId("summary");
    const body = document.querySelector("#uploads tbody");
    try {
      const s = await M.getJson("/api/purchases");
      line.textContent = s.lines === 0
        ? "No purchases yet. Upload a file above."
        : `${count(s.lines, "line")} on file${s.earliest ? `, dated ${s.earliest} to ${s.latest}` : ""}. ` +
          `${M.int(s.recentLines)} checked against recalls. ${count(s.oldLines, "line")} dated before ${s.cutoff} (older than ${s.months} months) raise no match.`;
      M.clear(body).append(...s.uploads.map(u => el("tr", {}, [
        el("td", { text: u.fileName }),
        el("td", { text: u.user }),
        el("td", { class: "num nowrap", text: M.when(u.uploadedAt) }),
        el("td", { class: "num", text: M.int(u.lines) }),
        el("td", { class: "num", text: M.int(u.added) }),
        el("td", { class: "num", text: M.int(u.duplicates) }),
      ])));
      if (s.uploads.length === 0) body.append(el("tr", {}, el("td", { colspan: 6, class: "muted", text: "No upload yet." })));
    } catch (e) {
      line.textContent = `The history could not be loaded. ${e.message}`;
    }
  }

  function template() {
    const url = URL.createObjectURL(new Blob([TEMPLATE], { type: "text/csv" }));
    const link = el("a", { href: url, download: "purchases-template.csv" });
    document.body.append(link);
    link.click();
    link.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  input.addEventListener("change", () => choose(input.files[0]));
  // a file dropped beside the box must not replace the page
  for (const type of ["dragover", "drop"]) document.addEventListener(type, e => e.preventDefault());
  drop.addEventListener("dragover", () => drop.classList.add("over"));
  drop.addEventListener("dragleave", () => drop.classList.remove("over"));
  drop.addEventListener("drop", e => {
    drop.classList.remove("over");
    choose(e.dataTransfer.files[0]);
  });
  confirm.addEventListener("click", store);
  byId("cancel").addEventListener("click", () => { reset(); say("note", ""); });
  byId("template").addEventListener("click", template);

  history();
})();
