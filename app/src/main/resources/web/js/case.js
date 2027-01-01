"use strict";
// the page a recall is run from: what is recalled, the next step, and where every unit stands
(() => {
  const M = MedSignal, { el } = M;
  M.header("recalls.html");
  const number = new URLSearchParams(location.search).get("recall") || "";
  const api = `/api/cases/${encodeURIComponent(number)}`;
  const $ = id => document.getElementById(id);
  const REFRESH_MS = 20000;

  let detail = null, tasks = [], units = [], viewer = false, refreshedAt = null;
  const drawn = {}; // what each part was last built from, so that a refresh never wipes what is being typed

  const banner = text => el("div", { class: "banner error", role: "alert", text });

  function fail(box, message) {
    M.clear($(box)).append(banner(message));
  }

  /** Rebuilds `node` when `key` changed, unless someone is typing in it. */
  function draw(id, key, build) {
    const node = $(id);
    const focused = document.activeElement;
    if (drawn[id] === key) return;
    if (node.contains(focused) && /^(INPUT|TEXTAREA|SELECT)$/.test(focused.tagName)) return;
    drawn[id] = key;
    M.clear(node).append(...[].concat(build()).filter(Boolean));
  }

  /** Sends one thing that was recorded, then shows where the case stands now. */
  async function send(button, errorBox, path, body) {
    M.clear($(errorBox));
    const user = M.currentUser();
    if (!user) {
      fail(errorBox, "Enter your name at the top right first: it is recorded with everything you do.");
      $("user-name")?.focus();
      return false;
    }
    button.disabled = true;
    try {
      await M.postJson(path, { ...body, user });
      document.activeElement?.blur();
      await load();
      return true;
    } catch (e) {
      fail(errorBox, e.status === 0 ? "Not recorded: the server cannot be reached. Try again." : `Not recorded: ${e.message}`);
      await load().catch(() => {});
      return false;
    } finally { button.disabled = false; }
  }

  function form(children, submit) {
    const node = el("form", { class: "record" }, children);
    node.addEventListener("submit", event => {
      event.preventDefault();
      submit(node.querySelector("button[type=submit]"), node);
    });
    return node;
  }

  const field = (label, control) => el("label", {}, [label, control]);
  const noteBox = (required, placeholder) => el("textarea", { name: "note", rows: 2, maxlength: 1000, required, placeholder });
  const submitButton = (text, primary) => el("button", { type: "submit", class: primary ? "primary" : null, text });

  // ---------- what is recalled, and this site ----------

  function showRecall(r) {
    $("title").textContent = `Recall ${r.recallNumber}`;
    $("lead").textContent = [r.firm, `reported ${r.reportDate}`, r.status].filter(Boolean).join(" · ");
    const fact = (name, value) => [el("dt", { text: name }), el("dd", { text: value || "–" })];
    draw("recall", r.recallNumber, () => [
      el("p", {}, M.classBadge(r.classification)),
      el("dl", { class: "facts words" }, [
        ...fact("Reason", r.reason), ...fact("Firm", r.firm), ...fact("NDCs", CaseWords.ndcs(r)), ...fact("Lots", CaseWords.lots(r)),
        ...fact("Product", r.productText), ...fact("Code text", r.codeText),
      ]),
      el("p", { class: "muted small", text: "NDCs and lots are read from the recall's own text and can be incomplete. Read the text too." }),
      r.sourceUrl ? el("p", {}, el("a", { href: r.sourceUrl, target: "_blank", rel: "noopener", text: "FDA record" })) : null,
    ]);
  }

  const today = () => new Date().toLocaleDateString(undefined, { year: "numeric", month: "short", day: "numeric" });

  async function showSite() {
    const box = M.clear($("site"));
    const unknown = text => box.append(el("p", {}, el("strong", { text })),
      el("p", { class: "small", text: "Compare the NDCs and lots above with your own records." }));
    let impact;
    try { impact = await M.getJson(`/api/impact/${encodeURIComponent(number)}`); } catch (e) {
      unknown("The check of this site's records is not available.");
      return;
    }
    // "No match found" is said only for an answer that was read and that says so: never for one not understood
    if (!impact || impact.recallNumber !== number || impact.found === undefined) {
      unknown("The check of this site's records could not be read.");
      return;
    }
    if (!impact.open) { unknown("The FDA lists this recall as closed, so it is not checked against your records."); return; }
    if (!impact.purchaseLines && !impact.formularyLines) {
      unknown("Nothing could be compared: no purchases and no formulary are loaded.");
      return;
    }
    const found = impact.found?.recall;
    if (found && !["affected", "cannot_tell", "no_match"].includes(found.answer)) {
      unknown("The check of this site's records could not be read.");
      return;
    }
    if (!found && impact.unnamed !== 0) {
      box.append(el("p", {}, M.badge("Cannot tell", "class-ii")),
        el("p", { text: `This recall gives no NDC, and ${M.int(impact.unnamed)} of your purchase lines have no product name. Compare the product and lots above with your own stock.` }));
      return;
    }
    if (!found || found.answer === "no_match") {
      box.append(
        el("p", {}, el("strong", { text: `No match found as of ${today()}` })),
        el("p", { class: "small", text: found?.why ?? "This recall was not found in the purchases or formulary loaded here. Records can be incomplete: check your own stock." }));
      return;
    }
    const e = found.evidence;
    box.append(
      el("p", {}, M.badge(found.answer === "affected" ? "Affected" : "Cannot tell", found.answer === "affected" ? "class-i" : "class-ii")),
      el("p", { text: found.why }),
      e ? el("blockquote", { class: "passage small" }, [e.before, el("mark", { text: e.found }), e.after]) : null,
      found.items?.length ? el("ul", { class: "plain small site-items" }, found.items.map(i => el("li", {}, [
        // each purchase carries its own answer: one lot can be recalled and the next one not named
        i.source === "purchase" ? M.itemAnswer(i.answer) : null,
        ` ${[i.label, i.ndc, i.lot ? `lot ${i.lot}` : i.source === "purchase" ? "no lot recorded" : null, i.supplier,
          i.purchasedOn ? `bought ${i.purchasedOn}` : null, i.source === "formulary" ? "on the formulary" : null].filter(Boolean).join(" · ")}`,
      ]))) : null);
  }

  // ---------- the steps ----------

  /** The steps of the case as it stands: since it was last opened. */
  function thisRound(events) {
    const closes = events.map((e, i) => e.step === "close" ? i : -1).filter(i => i >= 0);
    const from = detail.closed ? closes[closes.length - 2] : closes[closes.length - 1];
    return events.slice((from ?? -1) + 1);
  }

  function progress() {
    const round = thisRound(detail.events);
    const has = (...steps) => round.some(e => steps.includes(e.step));
    const p = detail.pulls;
    const notUs = detail.assessment === "not_us";
    const done = {
      assess: has("assess"),
      pull: p.total > 0 ? p.waiting === 0 : has("pull"),
      notify: has("notify"),
      return: has("return", "replace"),
      close: detail.closed,
    };
    // something newer than the last decision: it is to be assessed again
    if (detail.newSince.length) return { done: { ...done, assess: false, close: false }, current: "assess", notUs: false };
    const current = detail.closed ? null : !detail.events.length ? "assess" : notUs ? "close"
      : ["pull", "notify", "return"].find(s => !done[s]) ?? "close";
    return { done, current, notUs };
  }

  function showPath({ done, current, notUs }) {
    const names = { assess: "Assess", pull: "Pull", notify: "Notify", return: "Return or replace", close: "Close" };
    M.clear($("path")).append(...Object.entries(names).map(([step, name]) => {
      const skipped = notUs && !done[step] && ["pull", "notify", "return"].includes(step);
      const state = step === current ? "now" : done[step] ? "done" : skipped ? "skipped" : "todo";
      const word = { now: "Next", done: "Done", skipped: "Not needed", todo: "To do" }[state];
      return el("li", { class: state, "aria-current": state === "now" ? "step" : null }, [el("strong", { text: name }), el("span", { text: word })]);
    }));
  }

  const askable = () => {
    const closes = detail.events.filter(e => e.step === "close");
    const closedAt = closes.length ? closes[closes.length - 1].at : null;
    const newest = new Map(tasks.map(t => [t.unitId, t]));
    return units.filter(u => u.active).filter(u => {
      const t = newest.get(u.unitId);
      return !t || t.state === "cancelled" || (t.state === "confirmed" && closedAt !== null && t.doneAt <= closedAt);
    });
  };

  function addUnitForm(errorBox) {
    return form([field("New unit", el("input", { type: "text", name: "name", maxlength: 80, required: true, placeholder: "ICU, ED, OR…" })), submitButton("Add unit")],
      async (button, node) => {
        if (await send(button, errorBox, "/api/units", { name: node.elements.namedItem("name").value })) node.reset();
      });
  }

  function askForm(primary, errorBox = "step-error") {
    const open = askable();
    const manage = el("p", { class: "small" }, el("a", { href: "pulls.html#units", text: "Rename or turn off units" }));
    if (!units.some(u => u.active)) {
      return [el("p", { text: "Add the units that hold stock, such as ICU, ED, OR and main pharmacy. Then ask them to pull." }), addUnitForm(errorBox)];
    }
    if (!open.length) return [el("p", { text: "Every unit has been asked." }), addUnitForm(errorBox), manage];
    const boxes = open.map(u => el("label", { class: "choice" }, [el("input", { type: "checkbox", value: u.unitId, checked: true }), u.name]));
    const button = submitButton("", primary);
    const count = () => {
      const n = boxes.filter(b => b.firstChild.checked).length;
      button.textContent = `Ask ${n} ${n === 1 ? "unit" : "units"} to pull`;
      button.disabled = n === 0;
    };
    boxes.forEach(b => b.firstChild.addEventListener("change", count));
    count();
    const node = form([
      el("fieldset", { class: "choices" }, [el("legend", { text: "Units to ask" }), ...boxes]),
      field("Due within (hours)", el("input", { type: "number", name: "dueHours", min: 1, max: 720, step: 1, value: 24, required: true })),
      field("Note for the units (optional). No patient data.", noteBox(false, "Where to put what you pull")),
      button,
    ], (b, f) => send(b, errorBox, "/api/pulls", {
      recall: number,
      units: boxes.filter(x => x.firstChild.checked).map(x => x.firstChild.value),
      dueHours: Number(f.elements.namedItem("dueHours").value),
      note: f.elements.namedItem("note").value || null,
    }));
    return [node, manage];
  }

  function assessForm(primary) {
    const select = el("select", { name: "assessment", required: true }, [
      el("option", { value: "", text: "Choose…" }),
      ...Object.entries(CaseWords.ASSESSMENTS).map(([value, text]) => el("option", { value, text })),
    ]);
    return form([field("Does it affect us?", select), field("Note (optional). No patient data.", noteBox(false, "")), submitButton("Record assessment", primary)],
      (button, f) => send(button, "step-error", `${api}/steps`, { step: "assess", assessment: select.value, note: f.elements.namedItem("note").value || null }));
  }

  function stepForm(step, text, primary) {
    const closing = step === "close";
    const required = closing && detail.closeNeedsNote;
    const why = !required ? "" : detail.pulls.waiting ? `Say why: ${detail.pulls.waiting} not confirmed` : "Say why: nothing is recorded as pulled";
    return form([field(required ? "Note (needed). No patient data." : "Note (optional). No patient data.", noteBox(required, why)), submitButton(text, primary)],
      (button, f) => send(button, "step-error", `${api}/steps`, { step, assessment: null, note: f.elements.namedItem("note").value || null }));
  }

  function nextStep(current) {
    if (viewer) return el("p", { text: "A pharmacist records the steps. You can record a unit's count below." });
    const heading = text => el("h3", { text });
    const p = detail.pulls;
    switch (current) {
      case "assess": return [
        heading(detail.newSince.length ? "Next: assess again" : "Next: assess"),
        detail.newSince.length
          ? el("div", { class: "banner error", role: "alert", text: `${detail.newSince.join(". ")}. The last decision was made before this. Assess again: the earlier record stays.` })
          : el("p", { text: "Compare the recall with what this site holds, then record the answer." }),
        assessForm(true)];
      case "pull": return p.total === 0
        ? [heading("Next: pull the stock"), ...askForm(true), el("p", { class: "muted small", text: "No units to ask? Use \u201cRecord another step\u201d." })]
        : [heading(`Next: wait for ${p.waiting} ${p.waiting === 1 ? "unit" : "units"}`),
          el("p", { text: "Units confirm on the Pulls page. For a unit without a screen, print its sheet and record its count below." }),
          el("p", {}, el("a", { class: "button primary", href: `pulls.html?${new URLSearchParams({ sheet: number })}`, text: "Print pull sheets for waiting units" }))];
      case "notify": return [heading("Next: notify staff"), el("p", { text: "Tell prescribers and nurses what was pulled and what to use instead. Then record it." }), stepForm("notify", "Record staff notified", true)];
      case "return": {
        const select = el("select", { name: "what", required: true }, [el("option", { value: "return", text: "Returned to supplier" }), el("option", { value: "replace", text: "Replaced" })]);
        return [heading("Next: return or replace"),
          form([field("What was done", select), field("Note (optional). No patient data.", noteBox(false, "Return number, what replaced it")), submitButton("Record", true)],
            (button, f) => send(button, "step-error", `${api}/steps`, { step: select.value, assessment: null, note: f.elements.namedItem("note").value || null }))];
      }
      case "close": return [heading("Next: close the case"), stepForm("close", "Close the case", true)];
      default: return [heading("This case is closed"), el("p", { text: "To reopen it, assess it again under \u201cRecord another step\u201d." })];
    }
  }

  function otherStep() {
    const select = el("select", { name: "step" }, detail.allowed.map(s => el("option", { value: s, text: s === "assess" && detail.events.length ? "Assess again" : CaseWords.ACTIONS[s] ?? s })));
    const holder = el("div");
    const show = () => M.clear(holder).append(select.value === "assess" ? assessForm(false) : stepForm(select.value, CaseWords.ACTIONS[select.value], false));
    select.addEventListener("change", show);
    show();
    return [field("Step", select), holder];
  }

  // ---------- the units ----------

  function card(t) {
    const done = t.state === "confirmed" ? `${t.quantity} removed · ${t.doneBy}, ${CaseWords.at(t.doneAt)}`
      : t.state === "cancelled" ? `${t.doneBy}, ${CaseWords.at(t.doneAt)}` : `Due ${CaseWords.at(t.dueAt)}`;
    const actions = [];
    if (t.state === "waiting" || t.state === "overdue") {
      const quantity = el("input", { type: "number", name: "quantity", min: 0, max: 1000000, step: 1, required: true, inputmode: "numeric" });
      actions.push(el("details", {}, [el("summary", { text: "Record a count" }), form(
        [field("Quantity removed (0 = looked, found none)", quantity), field("Note, such as who signed the sheet", noteBox(false, "")), submitButton("Record count")],
        (button, f) => send(button, "board-error", `/api/pulls/${t.taskId}/confirm`, { quantity: Number(quantity.value), note: f.elements.namedItem("note").value || null }))]));
    }
    if (t.state !== "cancelled" && !viewer) {
      const reason = el("input", { type: "text", name: "reason", maxlength: 1000, required: true });
      actions.push(el("details", {}, [el("summary", { text: t.state === "confirmed" ? "Withdraw a wrong count" : "Cancel request" }),
        form([field("Why", reason), submitButton(t.state === "confirmed" ? "Withdraw" : "Cancel request")],
          button => send(button, "board-error", `/api/pulls/${t.taskId}/cancel`, { reason: reason.value }))]));
    }
    return el("li", { class: `unit ${t.state}` }, [
      el("div", { class: "unit-head" }, [el("strong", { text: t.unitName }), CaseWords.stateBadge(t.state)]),
      el("p", { class: "small", text: done }),
      t.note ? el("p", { class: "small muted", text: t.state === "cancelled" ? `Reason: ${t.note}` : t.note }) : null,
      el("div", { class: "no-print" }, actions),
    ]);
  }

  function showUnits() {
    const p = detail.pulls;
    const newest = [...new Map(tasks.map(t => [t.unitId, t])).values()];
    const rank = { overdue: 0, waiting: 1, confirmed: 2, cancelled: 3 };
    newest.sort((a, b) => rank[a.state] - rank[b.state] || a.unitName.localeCompare(b.unitName));
    $("pull-summary").textContent = p.total === 0 ? (p.cancelled ? "Every request was cancelled." : "No unit has been asked yet.")
      : `${CaseWords.summary(p)}. ${p.removed} removed in all.`;
    draw("board", JSON.stringify([viewer, newest.map(t => [t.taskId, t.state])]), () => newest.map(card));
    $("more").hidden = viewer || tasks.length === 0 || (!detail.newSince.length && (detail.closed || detail.assessment === "not_us"));
  }

  // ---------- history ----------

  function showHistory() {
    const rows = detail.events.map(e => ({ at: e.at, what: e.step === "assess" ? CaseWords.badge(e.assessment, false) : CaseWords.STEPS[e.step] ?? e.step, note: e.note, user: e.user }));
    for (const t of tasks) {
      for (const e of t.events) {
        const what = e.step === "confirmed" ? `${t.unitName}: ${e.quantity === 0 ? "looked, found none" : `${e.quantity} removed`}` : `${t.unitName}: request cancelled`;
        rows.push({ at: e.at, what, note: e.note, user: e.user });
      }
    }
    rows.sort((a, b) => Date.parse(`${a.at.slice(0, 19)}Z`) - Date.parse(`${b.at.slice(0, 19)}Z`));
    const body = M.clear(document.querySelector("#history tbody"));
    if (!rows.length) body.append(el("tr", {}, el("td", { colspan: 4, class: "muted", text: "Nothing recorded yet. Start by assessing the recall." })));
    else body.append(...rows.map(r => el("tr", {}, [
      el("td", {}, r.what), el("td", { class: "wrap-text", text: r.note ?? "–" }), el("td", { text: r.user }), el("td", { text: CaseWords.at(r.at) }),
    ])));
  }

  // ---------- loading ----------

  function render() {
    const at = progress();
    showRecall(detail.recall);
    showPath(at);
    const p = detail.pulls;
    const formKey = [viewer, at.current, detail.newSince, detail.closed, detail.closeNeedsNote, p.total, p.waiting, askable().map(u => u.unitId), units.some(u => u.active)];
    draw("next", JSON.stringify(formKey), () => nextStep(at.current));
    draw("other-body", JSON.stringify([detail.allowed, detail.closeNeedsNote, detail.events.length > 0]), otherStep);
    draw("more-body", JSON.stringify([askable().map(u => u.unitId), units.some(u => u.active)]), () => askForm(false, "board-error"));
    $("other").hidden = viewer;
    showUnits();
    showHistory();
    $("note-form").closest("section").hidden = viewer || detail.events.length === 0;
    $("content").hidden = false;
    $("links").hidden = false;
  }

  async function load() {
    try {
      const recall = encodeURIComponent(number);
      [detail, tasks, units] = await Promise.all([M.getJson(api), M.getJson(`/api/pulls?recall=${recall}&state=all`), M.getJson("/api/units")]);
    } catch (e) {
      if (!detail) throw e;
      M.clear($("offline")).append(banner(`Could not refresh: ${e.message} Showing the case as of ${refreshedAt.toLocaleTimeString()}.`));
      return;
    }
    refreshedAt = new Date();
    M.clear($("offline"));
    render();
  }

  $("note-form").addEventListener("submit", async event => {
    event.preventDefault();
    const note = $("note");
    if (await send(event.target.querySelector("button"), "note-error", `${api}/steps`, { step: "note", assessment: null, note: note.value })) note.value = "";
  });

  $("record-link").href = `report-recall.html?${new URLSearchParams({ recall: number })}`;
  $("sheet-link").href = `pulls.html?${new URLSearchParams({ sheet: number })}`;
  $("alternatives-link").href = `shortages.html?${new URLSearchParams({ recall: number })}`;

  (async () => {
    try {
      if (M.me) viewer = (await M.me().catch(() => null))?.role === "viewer";
      if (!number) throw new Error("No recall was given. Open a case from the Recalls page.");
      await load();
    } catch (e) {
      $("title").textContent = number ? `Recall ${number}` : "No recall given";
      M.showError(e);
      return;
    }
    showSite();
    setInterval(() => { if (!document.hidden) load(); }, REFRESH_MS);
    document.addEventListener("visibilitychange", () => { if (!document.hidden) load(); });
  })();
})();
