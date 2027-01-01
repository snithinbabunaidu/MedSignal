"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("alerts.html");

  const byId = id => document.getElementById(id);
  const list = byId("list");
  const errorBox = byId("error");
  const showAll = byId("show-all");
  const selectAll = byId("select-all");
  const bulkNote = byId("bulk-note");
  const bulkButton = byId("bulk-button");
  const selected = new Set();
  const unfolded = new Set(); // "<alert id>:<part>" of the details left open
  let alerts = [];
  let lastChecked = null;
  let readOnly = false; // viewers read; pharmacists and admins record steps

  const STATES = { open: "Not acknowledged", overdue: "Overdue", acknowledged: "Acknowledged", resolved: "Resolved" };
  const STEPS = {
    acknowledged: "Acknowledged", assigned: "Assigned", note: "Note", escalated: "Escalated",
    sent: "Message sent", send_failed: "Message not sent", resolved: "Resolved",
  };

  // times are stored in UTC without a zone mark; shown in this computer's time
  const date = text => new Date(`${text}Z`);
  const local = text => date(text).toLocaleString(undefined, { dateStyle: "medium", timeStyle: "short" });
  const waiting = a => a.state === "open" || a.state === "overdue";

  function span(ms) {
    const minutes = Math.max(1, Math.round(Math.abs(ms) / 60000));
    if (minutes < 60) return `${minutes} min`;
    const hours = Math.floor(minutes / 60);
    if (hours < 48) return `${hours} h ${minutes % 60} min`;
    return `${Math.floor(hours / 24)} days ${hours % 24} h`;
  }

  function dueWords(a) {
    if (a.state === "resolved") return "No action needed";
    if (a.state === "acknowledged") return `Acknowledged by ${a.acknowledgedBy}`;
    const left = date(a.dueAt) - Date.now();
    return left > 0 ? `${span(left)} left to acknowledge` : `Overdue by ${span(left)}`;
  }

  function answerBadge(a) {
    if (a.kind === "backlog") return null;
    if (a.answer === "affected") return el("span", { class: "badge fail", text: "Affected" });
    if (a.answer === "cannot_tell") return el("span", { class: "badge class-ii", text: "Cannot tell" });
    if (a.answer === "no_match") return el("span", { class: "badge", text: `No match found as of ${new Date().toLocaleDateString()}` });
    return el("span", { class: "badge", text: "Early announcement, not checked against your stock" });
  }

  function fail(target, e) {
    M.clear(target).append(el("div", { class: "banner error", role: "alert", text: e.message }));
  }

  function needName() {
    const name = M.currentUser();
    if (!name) fail(errorBox, new Error("Enter your name at the top right first: it is recorded with each step."));
    return name;
  }

  async function step(a, body, button) {
    const user = needName();
    if (!user) { errorBox.scrollIntoView(); return; }
    button.disabled = true;
    try {
      await M.postJson(`/api/alerts/${encodeURIComponent(a.alertId)}/steps`, { ...body, user });
      unfolded.delete(`${a.alertId}:assign`);
      unfolded.delete(`${a.alertId}:note`);
      await load();
    } catch (e) {
      button.disabled = false;
      fail(errorBox, e);
      errorBox.scrollIntoView();
    }
  }

  function fold(a, part, title, children) {
    const key = `${a.alertId}:${part}`;
    const node = el("details", { open: unfolded.has(key) }, [el("summary", { text: title }), ...children]);
    node.addEventListener("toggle", () => { if (node.open) unfolded.add(key); else unfolded.delete(key); });
    return node;
  }

  function assignForm(a) {
    const name = el("input", { type: "text", list: "people", maxlength: "120", required: true });
    const button = el("button", { type: "submit", text: "Assign" });
    return el("form", { onsubmit: e => { e.preventDefault(); step(a, { step: "assign", assignee: name.value }, button); } },
      [el("label", {}, ["Person", name]), button]);
  }

  function noteForm(a) {
    const note = el("textarea", { rows: "2", maxlength: "1000", required: true });
    const button = el("button", { type: "submit", text: "Add note" });
    return el("form", { onsubmit: e => { e.preventDefault(); step(a, { step: "note", note: note.value }, button); } },
      [el("label", {}, ["Note (no patient data)", note]), button]);
  }

  function history(a) {
    const items = [el("li", { text: `${local(a.raisedAt)}: raised. Due ${local(a.dueAt)}.` })];
    for (const e of a.events) {
      const note = e.step === "assigned" && e.note ? `to ${e.note.replace("\n", ". ")}` : e.note;
      items.push(el("li", { text: `${local(e.at)}: ${STEPS[e.step] ?? e.step} by ${e.user}${note ? `, ${note}` : ""}` }));
    }
    return el("ul", { class: "alert-history" }, items);
  }

  function card(a) {
    const box = waiting(a) && !readOnly
      ? el("input", { type: "checkbox", "aria-label": `Select ${a.title}`, checked: selected.has(a.alertId) })
      : null;
    if (box) box.addEventListener("change", () => {
      if (box.checked) selected.add(a.alertId); else selected.delete(a.alertId);
      bulkState();
    });
    const ack = waiting(a) && !readOnly ? el("button", { type: "button", class: "primary", text: "Acknowledge" }) : null;
    if (ack) ack.addEventListener("click", () => step(a, { step: "acknowledge" }, ack));
    const open = a.kind === "recall" ? "Open recall case" : a.kind === "backlog" ? "Open the Recalls page" : "Read the FDA announcement";
    const external = a.kind === "early_notice";
    const lastSend = [...a.events].reverse().find(e => e.step === "sent" || e.step === "send_failed");

    return el("article", { class: `panel alert-card ${a.state}` }, [
      el("div", { class: "alert-top" }, [
        box,
        M.classBadge(a.classification),
        el("span", { class: `badge ${a.state === "overdue" ? "escalate" : "open"}`, text: STATES[a.state] ?? a.state }),
        answerBadge(a),
        el("span", { class: "alert-due", text: dueWords(a) }),
      ]),
      el("h2", { text: a.title }),
      a.recallNumber ? el("p", { class: "small num", text: `Recall ${a.recallNumber}` }) : null,
      el("p", { class: "small", text: a.detail }),
      a.assignedTo ? el("p", { class: "small" }, [el("strong", { text: "Assigned to: " }), a.assignedTo]) : null,
      lastSend && lastSend.step === "send_failed" && waiting(a)
        ? el("p", { class: "small" }, el("strong", { text: "The message could not be sent. Tell the team another way." }))
        : null,
      el("div", { class: "alert-actions" }, [
        ack,
        a.link ? el("a", { href: a.link, target: external ? "_blank" : null, rel: external ? "noopener" : null, text: open }) : null,
      ]),
      a.state !== "resolved" && !readOnly ? fold(a, "assign", "Assign to a person", [assignForm(a)]) : null,
      readOnly ? null : fold(a, "note", "Add a note", [noteForm(a)]),
      fold(a, "history", "History", [history(a)]),
    ]);
  }

  function bulkState() {
    const ids = alerts.filter(waiting).map(a => a.alertId);
    bulkButton.disabled = selected.size === 0;
    bulkButton.textContent = selected.size ? `Acknowledge selected (${selected.size})` : "Acknowledge selected";
    selectAll.checked = ids.length > 0 && ids.every(id => selected.has(id));
  }

  function checkedWords() {
    return lastChecked ? `Last checked ${local(lastChecked.slice(0, 19))}.` : "Recalls have not been checked for alerts yet.";
  }

  function render() {
    for (const id of [...selected]) if (!alerts.some(a => a.alertId === id && waiting(a))) selected.delete(id);
    byId("checked").textContent = checkedWords();
    const count = state => alerts.filter(a => a.state === state).length;
    M.clear(byId("summary")).append(...(alerts.length ? [
      el("span", { class: "badge escalate", text: `${count("overdue")} overdue` }),
      el("span", { class: "badge open", text: `${count("open")} not acknowledged` }),
      el("span", { class: "badge", text: `${count("acknowledged")} acknowledged` }),
    ] : []));
    byId("bulk").hidden = readOnly || !alerts.some(waiting);
    M.clear(list);
    if (alerts.length === 0)
      list.append(M.empty(showAll.checked ? "No alerts yet" : "No open alerts", `${checkedWords()} New recalls that concern this site appear here.`));
    else list.append(...alerts.map(card));
    bulkState();
  }

  async function load() {
    try {
      const [found, jobs] = await Promise.all([
        M.getJson(`/api/alerts?state=${showAll.checked ? "all" : "open"}`),
        M.getJson("/api/jobs").catch(() => []),
      ]);
      const job = (Array.isArray(jobs) ? jobs : []).find(j => j.name === "alerts");
      alerts = found;
      lastChecked = job ? job.lastSuccessAt : null;
      M.clear(errorBox);
      if (job && job.lastOk === false)
        fail(errorBox, new Error("The last check for new alerts failed. This list may be out of date. Check the Recalls page."));
      render();
    } catch (e) {
      fail(errorBox, new Error(`${e.message} The alerts below may be out of date.`));
      if (alerts.length === 0) M.clear(list);
    }
  }

  selectAll.addEventListener("change", () => {
    selected.clear();
    if (selectAll.checked) alerts.filter(waiting).forEach(a => selected.add(a.alertId));
    render();
  });
  showAll.addEventListener("change", load);
  byId("reload").addEventListener("click", load);

  byId("bulk").addEventListener("submit", async event => {
    event.preventDefault();
    const user = needName();
    if (!user || selected.size === 0) return;
    bulkButton.disabled = true;
    const result = byId("bulk-result");
    try {
      const done = await M.postJson("/api/alerts/acknowledge", { ids: [...selected], note: bulkNote.value || null, user });
      result.textContent = `${done.acknowledged} acknowledged.${done.skipped ? ` ${done.skipped} were already done.` : ""}`;
      selected.clear();
      bulkNote.value = "";
      await load();
    } catch (e) { fail(errorBox, e); bulkState(); }
  });

  // settings, for admins

  const settingsResult = byId("settings-result");

  function showSettings(s) {
    byId("settings").hidden = false;
    byId("kind").value = s.kind;
    byId("minimum").value = s.minimumClass;
    byId("due-1").value = s.dueClassI;
    byId("due-2").value = s.dueClassII;
    byId("due-3").value = s.dueClassIII;
    const saved = u => u ? `Saved: ${u.host}, ending ${u.last4}. Leave the field empty to keep it.` : "None saved.";
    byId("webhook-saved").textContent = saved(s.webhook);
    byId("escalation-saved").textContent = saved(s.escalation);
    byId("test-webhook").disabled = !s.webhook;
    byId("test-escalation").disabled = !s.escalation;
    for (const id of ["webhook", "escalation"]) { byId(id).value = ""; byId(`${id}-remove`).checked = false; }
    byId("public-url").textContent = s.publicUrl
      ? `Links in messages point to ${s.publicUrl}.`
      : "Messages carry no link: set MEDSIGNAL_PUBLIC_URL on the server to add one.";
  }

  // an address left out is kept, an empty one is removed
  function address(id) {
    if (byId(`${id}-remove`).checked) return "";
    const typed = byId(id).value.trim();
    return typed || null;
  }

  byId("settings-form").addEventListener("submit", async event => {
    event.preventDefault();
    const user = needName();
    if (!user) { settingsResult.textContent = "Enter your name at the top right first."; return; }
    try {
      showSettings(await M.postJson("/api/alert-settings", {
        webhookUrl: address("webhook"), kind: byId("kind").value, escalationUrl: address("escalation"),
        dueClassI: Number(byId("due-1").value), dueClassII: Number(byId("due-2").value),
        dueClassIII: Number(byId("due-3").value), minimumClass: byId("minimum").value, user,
      }));
      settingsResult.textContent = "Saved.";
    } catch (e) { settingsResult.textContent = `Not saved: ${e.message}`; }
  });

  for (const target of ["webhook", "escalation"]) {
    byId(`test-${target}`).addEventListener("click", async () => {
      settingsResult.textContent = "Sending…";
      try {
        settingsResult.textContent = (await M.postJson("/api/alert-settings/test", { target })).message;
      } catch (e) { settingsResult.textContent = `Not sent: ${e.message}`; }
    });
  }

  async function start() {
    const me = M.me ? await M.me().catch(() => null) : null;
    readOnly = Boolean(me && me.role === "viewer");
    load();
    if (!me || me.role === "admin") M.getJson("/api/alert-settings").then(showSettings).catch(() => {});
    M.getJson("/api/users").then(found => {
      const users = Array.isArray(found) ? found : (found && found.users) || [];
      byId("people").append(...users.filter(u => u.active !== false).map(u => el("option", { value: u.name || u.username })));
    }).catch(() => {}); // not allowed for this role: the name is typed
  }

  // refreshes itself, but not while someone is typing or filling in a form
  setInterval(() => {
    const busy = document.activeElement && document.activeElement.matches("input[type=text], textarea");
    const filling = [...unfolded].some(k => !k.endsWith(":history")) || bulkNote.value;
    if (!busy && !filling && document.visibilityState === "visible") load();
  }, 60000);

  start();
})();
