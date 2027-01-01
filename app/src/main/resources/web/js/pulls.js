"use strict";
// what a unit has to pull, for a phone held in one hand, and the paper sheets for units without one
(() => {
  const M = MedSignal, { el } = M;
  M.header("pulls.html");
  const $ = id => document.getElementById(id);
  const query = new URLSearchParams(location.search);
  const sheet = query.get("sheet");
  const REFRESH_MS = 20000;
  const STORED = "medsignal.unit";

  let units = [], tasks = [], unitId = query.get("unit") || localStorage.getItem(STORED) || "";
  const recalls = new Map(); // recall number -> its texts, kept so that the list still reads offline
  const cards = new Map(); // task id -> its card, kept so that a refresh never wipes a typed count

  const banner = text => el("div", { class: "banner error", role: "alert", text });
  const isOpen = t => t.state === "waiting" || t.state === "overdue";

  async function recallOf(number) {
    if (!recalls.has(number)) {
      try { recalls.set(number, (await M.getJson(`/api/cases/${encodeURIComponent(number)}`)).recall); } catch (e) { return null; }
    }
    return recalls.get(number);
  }

  function facts(r) {
    if (!r) return el("p", { class: "banner error", text: "The product details did not load. Check the recall before pulling." });
    const fact = (name, value) => [el("dt", { text: name }), el("dd", { text: value || "–" })];
    return el("dl", { class: "facts words" }, [
      ...fact("Product", r.productText), ...fact("NDC", CaseWords.ndcs(r)), ...fact("Lots", CaseWords.lots(r)), ...fact("Code text", r.codeText),
    ]);
  }

  // ---------- my list ----------

  function card(task, recall) {
    const error = el("div", { "aria-live": "assertive" });
    const quantity = el("input", { type: "text", inputmode: "numeric", autocomplete: "off", id: `q-${task.taskId}` });
    const note = el("input", { type: "text", maxlength: 1000, id: `n-${task.taskId}` });
    const removed = el("button", { type: "button", class: "primary big", text: "Removed this quantity" });
    const none = el("button", { type: "button", class: "big", text: "Looked, found none" });

    async function confirm(count) {
      M.clear(error);
      const user = M.currentUser();
      if (!user) {
        error.append(banner("Enter your name at the top of the page first: it is recorded with your count."));
        $("user-name")?.focus();
        return;
      }
      const what = count === 0 ? "looked and found none" : `removed ${count}`;
      if (!await M.confirm({ title: `${task.unitName}: ${what}?`, text: `Recall ${task.recallNumber}. This is recorded with your name.`, confirmLabel: "Record" })) return;
      removed.disabled = none.disabled = true;
      try {
        await M.postJson(`/api/pulls/${task.taskId}/confirm`, { quantity: count, note: note.value.trim() || null, user });
        M.clear($("confirmed-message")).append(el("div", { class: "banner note", text: `Recorded: ${task.unitName} ${what}, recall ${task.recallNumber}.` }));
        $("confirmed-message").scrollIntoView({ block: "nearest" });
        document.activeElement?.blur();
        await load();
      } catch (e) {
        error.append(banner(e.status === 0 ? "Not recorded: no connection. Your count is still here. Try again." : `Not recorded: ${e.message}`));
        if (e.status === 409) await load();
      } finally { removed.disabled = none.disabled = false; }
    }

    removed.addEventListener("click", () => {
      const text = quantity.value.trim();
      if (!/^\d+$/.test(text) || Number(text) === 0) {
        M.clear(error).append(banner("Type how many you removed. If there were none, press \u201cLooked, found none\u201d."));
        quantity.focus();
        return;
      }
      confirm(Number(text));
    });
    none.addEventListener("click", () => confirm(0));

    const state = el("span");
    const node = el("section", { class: "panel pull" }, [
      el("div", { class: "unit-head" }, [el("h3", {}, el("a", { href: CaseWords.link(task.recallNumber), text: `Recall ${task.recallNumber}` })), state]),
      recall ? el("p", {}, [M.classBadge(recall.classification), " ", recall.reason ?? ""]) : null,
      facts(recall),
      task.askNote ? el("p", { class: "ask-note" }, [el("strong", { text: "Pharmacy says: " }), task.askNote]) : null,
      el("p", { class: "small muted", text: `Asked by ${task.askedBy}. Due ${CaseWords.at(task.dueAt)}.` }),
      el("label", { for: quantity.id, text: "Quantity removed" }), quantity,
      el("label", { for: note.id, text: "Note (optional). No patient data." }), note,
      removed, none, error,
    ]);
    return { node, state, complete: Boolean(recall) };
  }

  async function showList() {
    const select = $("unit");
    const mine = units.filter(u => u.active || u.unitId === unitId || tasks.some(t => t.unitId === u.unitId && isOpen(t)));
    if (document.activeElement !== select) {
      M.clear(select).append(el("option", { value: "", text: "Choose your unit…" }), ...mine.map(u => {
        const n = tasks.filter(t => t.unitId === u.unitId && isOpen(t)).length;
        return el("option", { value: u.unitId, text: `${u.name}${u.active ? "" : " (turned off)"}${n ? `, ${n} to pull` : ""}` });
      }));
      select.value = mine.some(u => u.unitId === unitId) ? unitId : "";
    }
    const list = $("todo");
    const wanted = unitId;
    const open = tasks.filter(t => t.unitId === unitId && isOpen(t))
      .sort((a, b) => a.dueAt.localeCompare(b.dueAt));
    const texts = await Promise.all(open.map(t => recallOf(t.recallNumber)));
    if (wanted !== unitId) return; // another unit was chosen while the texts loaded

    for (const [id, c] of cards) if (!open.some(t => t.taskId === id)) { c.node.remove(); cards.delete(id); }
    list.querySelectorAll(":scope > :not(.pull)").forEach(n => n.remove());
    open.forEach((task, i) => {
      let c = cards.get(task.taskId);
      if (!c || (!c.complete && texts[i])) {
        const made = card(task, texts[i]);
        if (c) c.node.replaceWith(made.node);
        cards.set(task.taskId, made);
        c = made;
      }
      M.clear(c.state).append(CaseWords.stateBadge(task.state));
      if (!c.node.isConnected) list.append(c.node);
    });
    if (!open.length) {
      list.append(!units.length ? M.empty("No units yet", "A pharmacist adds them under Manage units, below.")
        : !unitId ? M.empty("Choose your unit", "It is remembered on this device.")
        : M.empty("Nothing waiting for this unit", `As of ${new Date().toLocaleTimeString()}. This list refreshes by itself.`));
    }

    const print = $("print-list");
    print.hidden = !open.length;
    print.href = `pulls.html?${new URLSearchParams({ sheet: "all", unit: unitId })}`;

    const done = tasks.filter(t => t.unitId === unitId && !isOpen(t)).reverse().slice(0, 20);
    M.clear($("done")).append(...(done.length ? done.map(t => el("li", {
      text: t.state === "confirmed"
        ? `Recall ${t.recallNumber}: ${t.quantity === 0 ? "found none" : `${t.quantity} removed`} · ${t.doneBy}, ${CaseWords.at(t.doneAt)}`
        : `Recall ${t.recallNumber}: request cancelled by ${t.doneBy}: ${t.note}`,
    })) : [el("li", { class: "muted", text: "Nothing recorded yet." })]));
  }

  // ---------- units ----------

  async function saveUnit(button, body) {
    M.clear($("unit-error"));
    const user = M.currentUser();
    if (!user) { $("unit-error").append(banner("Enter your name at the top of the page first.")); $("user-name")?.focus(); return false; }
    button.disabled = true;
    try {
      await M.postJson("/api/units", { ...body, user });
      document.activeElement?.blur();
      await load();
      return true;
    } catch (e) { $("unit-error").append(banner(`Not saved: ${e.message}`)); return false; } finally { button.disabled = false; }
  }

  let unitsDrawn = "";
  function showUnits() {
    const key = JSON.stringify(units);
    if (key === unitsDrawn || $("unit-list").contains(document.activeElement)) return;
    unitsDrawn = key;
    M.clear($("unit-list")).append(...units.map(u => {
      const name = el("input", { type: "text", value: u.name, maxlength: 80, required: true, "aria-label": `Name of ${u.name}` });
      const rename = el("button", { type: "submit", text: "Rename" });
      const toggle = el("button", { type: "button", text: u.active ? "Turn off" : "Turn on" });
      toggle.addEventListener("click", () => saveUnit(toggle, { unitId: u.unitId, active: !u.active }));
      const form = el("form", { class: "unit-row" }, [name, rename, toggle, u.active ? null : M.badge("Turned off", "dismiss")]);
      form.addEventListener("submit", event => { event.preventDefault(); saveUnit(rename, { unitId: u.unitId, name: name.value }); });
      return el("li", {}, form);
    }));
  }

  // ---------- paper sheets ----------

  async function showSheets() {
    const only = query.get("unit");
    const open = tasks.filter(t => isOpen(t) && (sheet === "all" || t.recallNumber === sheet) && (!only || t.unitId === only));
    const texts = new Map(await Promise.all([...new Set(open.map(t => t.recallNumber))].map(async n => [n, await recallOf(n)])));
    const byUnit = new Map();
    for (const t of open) byUnit.set(t.unitId, [...(byUnit.get(t.unitId) ?? []), t]);
    const line = label => el("p", { class: "write" }, [el("span", { text: label }), el("span", { class: "line" })]);
    const box = M.clear($("sheets"));
    if (!byUnit.size) box.append(M.empty("Nothing to print", "No unit is waiting. Ask units to pull from the recall's case first."));
    for (const own of byUnit.values()) {
      box.append(el("article", { class: "sheet" }, [
        el("h1", { text: `Pull sheet: ${own[0].unitName}` }),
        el("p", { class: "small", text: `Printed ${new Date().toLocaleString()}. Remove the stock below and set it apart. Write 0 if you looked and found none. Return this sheet to the pharmacy.` }),
        ...own.map(t => {
          const r = texts.get(t.recallNumber);
          return el("section", {}, [
            el("h2", { text: `Recall ${t.recallNumber}${r ? `, ${r.classification}` : ""}` }),
            r?.reason ? el("p", { text: r.reason }) : null,
            facts(r),
            t.askNote ? el("p", { text: `Pharmacy says: ${t.askNote}` }) : null,
            el("p", { text: `Due ${CaseWords.at(t.dueAt)}` }),
            line("Quantity removed"), line("Name"), line("Signature"), line("Date and time"),
          ]);
        }),
      ]));
    }
  }

  // ---------- loading ----------

  async function load() {
    try {
      [units, tasks] = await Promise.all([M.getJson("/api/units"), M.getJson("/api/pulls?state=all")]);
    } catch (e) {
      M.clear($("offline")).append(banner(e.status === 0
        ? "No connection. The list may be out of date, and counts cannot be recorded until it is back."
        : `Could not load: ${e.message}`));
      if (!units.length && !cards.size) M.clear(sheet ? $("sheets") : $("todo"));
      return;
    }
    M.clear($("offline"));
    if (sheet) { await showSheets(); return; }
    showUnits();
    await showList();
  }

  if (sheet) {
    $("app").hidden = true;
    $("sheet").hidden = false;
    $("print").addEventListener("click", () => window.print());
    load();
    return;
  }

  $("unit").addEventListener("change", event => {
    unitId = event.target.value;
    localStorage.setItem(STORED, unitId);
    M.clear($("confirmed-message"));
    event.target.blur();
    showList();
  });

  $("add-unit").addEventListener("submit", async event => {
    event.preventDefault();
    const input = $("new-unit");
    if (await saveUnit(event.target.querySelector("button"), { name: input.value })) input.value = "";
  });

  if (location.hash === "#units") $("units").open = true;

  (async () => {
    // a viewer confirms pulls but does not manage units
    if (M.me && (await M.me().catch(() => null))?.role === "viewer") $("units").hidden = true;
    await load();
    setInterval(() => { if (!document.hidden) load(); }, REFRESH_MS);
    document.addEventListener("visibilitychange", () => { if (!document.hidden) load(); });
  })();
})();
