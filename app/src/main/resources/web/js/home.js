// The home page: what is overdue, the three questions of the morning, what else is open and the first-run
// steps, from /api/home. js/today.js draws the signals and the changes.
"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("index.html");

  const signals = document.getElementById("signals");
  const actions = document.getElementById("actions");
  const changes = document.getElementById("changes");
  const waiting = document.getElementById("waiting");
  const overdue = document.getElementById("overdue");
  const freshness = document.getElementById("freshness");
  const stale = document.getElementById("stale");
  const setupBox = document.getElementById("setup");
  const DISMISSED = "medsignal.setup.dismissed";
  let loadedAt = 0;

  const count = (n, one, many) => `${M.int(n)} ${n === 1 ? one : many || `${one}s`}`;

  function action(marks, title, detail, href, label, name) {
    return el("li", {}, [
      el("div", { class: "what" }, [
        marks.length ? el("div", { class: "marks" }, marks) : null,
        el("strong", { text: title }),
        detail ? el("span", { class: "muted", text: detail }) : null,
      ]),
      el("a", { class: "button primary", href, text: label, "aria-label": name }),
    ]);
  }

  /** What is past its time, above everything else. */
  function renderOverdue(page) {
    const list = [];
    const a = page.alerts, p = page.pulls;
    if (a && a.overdue > 0)
      list.push(action([M.badge("Overdue", "fail")], `${count(a.overdue, "alert")} past the time to acknowledge`,
        `${count(a.open, "alert")} open in all.`, "alerts.html", "Open alerts"));
    if (p && p.overdue > 0)
      list.push(action([M.badge("Overdue", "fail")], `${count(p.overdue, "pull")} past the time asked`,
        `${count(p.waiting, "pull")} waiting in ${count(p.units, "unit")}.`, "pulls.html", "See pulls"));
    overdue.hidden = list.length === 0;
    M.clear(overdue);
    if (list.length) overdue.append(el("ul", { class: "todo" }, list));
  }

  /** The recalls that wait for somebody: the most serious first. */
  function todo(page) {
    const list = [];
    const r = page.recalls;
    if (!r) return list;
    const mayAct = M.can("pharmacist");
    for (const u of r.urgent) {
      const label = !mayAct ? "See recall" : u.news ? "Assess again" : u.hasCase ? "Continue case" : "Open case";
      list.push(action([M.answerBadge(u.answer), M.classBadge(u.classification)],
        [u.recallNumber, u.firm].filter(Boolean).join(", "),
        u.news ? `${u.news}. ${u.product || u.why}` : u.product || u.why,
        `case.html?${new URLSearchParams({ recall: u.recallNumber })}`,
        label, `${label}: ${u.recallNumber}`));
    }
    const more = r.urgentTotal - r.urgent.length;
    if (more > 0)
      list.push(action([M.answerBadge("affected")], `${count(more, "more recall")} to act on`, null, "recalls.html?answer=affected", "See all"));
    if (r.toCheck > 0)
      list.push(action([M.answerBadge("cannot_tell")], `${count(r.toCheck, "recall")} to assess`,
        `${M.int(r.toCheckClassOne)} of them ${r.toCheckClassOne === 1 ? "is" : "are"} Class I. They may include your stock. Read each one and record what you found.`,
        "recalls.html?answer=cannot_tell", mayAct ? "Assess" : "See recalls"));
    return list;
  }

  /** The answer about recalls. When nothing could be matched it says so, and what to do: never a calm line. */
  function recallAnswer(page) {
    const line = page.answers.recalls;
    if (!page.recalls)
      return M.empty(line, "This does not mean nothing is affected. Check the recall list and supplier notices, and tell your administrator.",
        el("a", { class: "button", href: "recalls.html?view=all", text: "Open the recall list" }));
    if (page.setup.formulary !== true && page.setup.purchases !== true)
      return M.empty(line, "Upload your formulary or your purchases, so that recalls can be compared with what you stock.",
        el("a", { class: "button primary", href: "formulary.html", text: "Upload formulary" }));
    if (!page.freshness.newestReport)
      return M.empty(line, "Nothing could be compared. Check supplier notices and tell your administrator.",
        el("a", { class: "button", href: "health.html", text: "Data health" }));
    return el("p", { class: "q-answer", text: line });
  }

  /** The counts by class and what the answer does not cover. */
  function recallNotes(page) {
    const r = page.recalls;
    if (!r || !page.freshness.newestReport) return null;
    const notes = r.byClass.map(c => `${c.classification}: ${[c.affected ? `${M.int(c.affected)} affected` : null,
      c.cannotTell ? `${M.int(c.cannotTell)} cannot tell` : null].filter(Boolean).join(", ")}.`);
    if (page.freshness.stale) notes.push("Newer recalls may be missing.");
    notes.push("Follow supplier notices too.");
    return el("p", { class: "muted small", text: notes.join(" ") });
  }

  /** Recalls of formulary drugs that no purchase matches: not asked for, but never left unsaid. */
  function unbought(page) {
    const n = page.recalls ? page.recalls.notBought : 0;
    if (!n) return null;
    return el("p", { class: "muted small" }, [
      `${count(n, "more recall is", "more recalls are")} for drugs on your formulary that no purchase file shows you bought. `,
      el("a", { href: "recalls.html?answer=cannot_tell#not-bought", text: "See them" }),
    ]);
  }

  function renderRecalls(page) {
    const list = todo(page);
    M.clear(actions).append(...[
      recallAnswer(page),
      list.length ? el("ul", { class: "todo" }, list) : null,
      recallNotes(page),
      unbought(page),
    ].filter(Boolean));
  }

  /** What else waits for somebody, one line each. A part that could not be read says so. */
  function renderWaiting(page) {
    const a = page.alerts, p = page.pulls, cases = page.openCases;
    const line = (href, text) => el("li", {}, el("a", { href, text }));
    const unknown = text => el("li", { text });
    const items = [
      p ? line("pulls.html", p.waiting ? `${count(p.waiting, "pull")} waiting in ${count(p.units, "unit")}` : "No pull is waiting")
        : unknown("Pulls are not available"),
      a ? line("alerts.html", a.open ? `${count(a.open, "alert")} open, ${M.int(a.overdue)} overdue` : "No alert is open")
        : unknown("Alerts are not available"),
      cases === undefined || cases === null ? unknown("Cases are not available")
        : line("recalls.html#cases", cases ? `${count(cases, "recall case")} open` : "No recall case is open"),
    ];
    if (page.shortages !== undefined && page.shortages !== null)
      items.push(page.shortages === 0 ? unknown("No drug on your formulary is listed as in shortage")
        : line("shortages.html", `${count(page.shortages, "drug")} on your formulary in shortage`));
    M.clear(waiting).append(...items);
  }

  function renderFreshness(page) {
    const f = page.freshness;
    // a quiet FDA is said plainly: it is not a fault here, so there is no banner for it
    if (f.sourceQuiet)
      M.clear(freshness).append("Checked ", M.ago(f.lastFeedSuccess), `. The FDA's newest report is from ${f.newestReport}.`);
    else
      M.clear(freshness).append(
        "Recall data: ",
        f.newestReport ? `newest FDA report ${f.newestReport}` : "none loaded",
        ". Last successful update: ",
        f.lastFeedSuccess ? M.ago(f.lastFeedSuccess) : "never recorded",
        ".");
    stale.hidden = !f.stale;
    if (f.stale)
      M.clear(stale).append(el("div", {}, [
        el("strong", { text: "Recall data is out of date. " }),
        "There has been no successful check for new recalls in the last 24 hours. Recent ones may be missing here. Check FDA and supplier notices, and tell your administrator. ",
        el("a", { href: "health.html", text: "Data health" }),
      ]));
  }

  const STEPS = [
    ["users", "Create users", "Give each person their own sign-in.", "admin.html", "Add users", "admin"],
    ["formulary", "Upload the formulary", "The drugs you stock, as a CSV file.", "formulary.html", "Upload", "pharmacist"],
    ["purchases", "Upload purchases", "Lots received, so answers can be exact.", "purchases.html", "Upload", "pharmacist"],
    ["units", "Add units", "The wards that are asked to pull stock.", "pulls.html", "Add units", "pharmacist"],
    ["checked", "Check a first package", "Scan any box to see the three answers.", "scan.html", "Check", "viewer"],
  ];

  function renderSetup(page) {
    const steps = STEPS.filter(([key, , , , , role]) => page.setup[key] !== null && page.setup[key] !== undefined && M.can(role));
    const open = steps.filter(([key]) => !page.setup[key]);
    setupBox.hidden = open.length === 0 || localStorage.getItem(DISMISSED) === "yes";
    if (setupBox.hidden) return;
    M.clear(document.getElementById("setup-steps")).append(...steps.map(([key, title, detail, href, label]) => {
      const done = page.setup[key];
      return el("li", {}, [
        el("div", { class: "what" }, [el("strong", { text: `${title}: ${done ? "done" : "to do"}` }), el("span", { class: "muted", text: detail })]),
        done ? null : el("a", { class: "button", href, text: label }),
      ]);
    }));
  }

  /** The navigation lists the signal pages by the same answer. Nothing is changed when it could not be read. */
  function signalLinks(page) {
    if (!page.signals) return;
    sessionStorage.setItem("medsignal.signals", page.signalsPublished ? "yes" : "no");
    if (page.signalsPublished) document.body.dataset.signals = "yes";
    else delete document.body.dataset.signals;
  }

  async function load() {
    loadedAt = Date.now();
    try {
      await M.me();
      const page = await M.getJson("/api/home");
      renderFreshness(page);
      renderOverdue(page);
      Morning.signals(signals, page);
      renderRecalls(page);
      Morning.changes(changes, page);
      renderWaiting(page);
      renderSetup(page);
      signalLinks(page);
    } catch (e) {
      if (e.status === 401) return;
      // old answers must not stay on screen as if they were current
      freshness.textContent = "The page could not be loaded.";
      overdue.hidden = true;
      M.clear(actions).append(M.empty("What needs action is not known.", M.errorText(e),
        el("button", { type: "button", class: "primary", text: "Try again", onclick: load })));
      M.clear(signals).append(el("p", { text: "Not known: the page could not be loaded." }));
      M.clear(changes).append(el("p", { text: "Not known: the page could not be loaded." }));
      M.clear(waiting).append(el("li", { text: "Not known" }));
    }
  }

  document.getElementById("setup-dismiss").addEventListener("click", () => {
    localStorage.setItem(DISMISSED, "yes");
    setupBox.hidden = true;
    M.toast("The setup steps are hidden. Help explains each of them.");
  });

  // a tab left open overnight is read again when it is looked at
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && Date.now() - loadedAt > 5 * 60 * 1000) load();
  });
  window.addEventListener("online", load);
  load();
})();
