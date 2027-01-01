// The home page: what needs doing, the site's figures, what is new and the first-run steps, from /api/home.
"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("index.html");

  const actions = document.getElementById("actions");
  const figures = document.getElementById("figures");
  const news = document.getElementById("news");
  const freshness = document.getElementById("freshness");
  const stale = document.getElementById("stale");
  const setupBox = document.getElementById("setup");
  const signals = document.getElementById("signals");
  const DISMISSED = "medsignal.setup.dismissed";
  let loadedAt = 0;

  const count = (n, one, many) => `${M.int(n)} ${n === 1 ? one : many || `${one}s`}`;

  function action(marks, title, detail, href, label) {
    return el("li", {}, [
      el("div", { class: "what" }, [
        marks.length ? el("div", { class: "marks" }, marks) : null,
        el("strong", { text: title }),
        detail ? el("span", { class: "muted", text: detail }) : null,
      ]),
      el("a", { class: "button primary", href, text: label }),
    ]);
  }

  /** Everything that waits for somebody, the most pressing first. */
  function todo(page) {
    const list = [];
    const r = page.recalls;
    if (page.alerts && page.alerts.overdue > 0)
      list.push(action([M.badge("Overdue", "fail")], `${count(page.alerts.overdue, "alert")} past the time to acknowledge`,
        `${count(page.alerts.open, "alert")} open in all.`, "alerts.html", "Open alerts"));
    if (r) {
      for (const u of r.urgent) {
        const mayAct = M.can("pharmacist");
        list.push(action([M.answerBadge(u.answer), M.classBadge(u.classification)],
          [u.recallNumber, u.firm].filter(Boolean).join(", "),
          u.news ? `${u.news}. ${u.product || u.why}` : u.product || u.why,
          `case.html?${new URLSearchParams({ recall: u.recallNumber })}`,
          !mayAct ? "See recall" : u.news ? "Assess again" : u.hasCase ? "Continue case" : "Open case"));
      }
      const more = r.urgentTotal - r.urgent.length;
      if (more > 0)
        list.push(action([M.answerBadge("affected")], `${count(more, "more recall")} to act on`, null, "recalls.html?answer=affected", "See all"));
      if (r.toCheck > 0)
        list.push(action([M.answerBadge("cannot_tell")], `${count(r.toCheck, "recall")} to assess`,
          `${M.int(r.toCheckClassOne)} of them ${r.toCheckClassOne === 1 ? "is" : "are"} Class I. They may include your stock. Read each one and record what you found.`,
          "recalls.html?answer=cannot_tell", "Assess"));
    }
    if (page.pulls && page.pulls.waiting > 0)
      list.push(action(page.pulls.overdue > 0 ? [M.badge("Overdue", "fail")] : [],
        `${count(page.pulls.waiting, "pull")} waiting in ${count(page.pulls.units, "unit")}`,
        page.pulls.overdue > 0 ? `${M.int(page.pulls.overdue)} past the time asked.` : "Units have not confirmed yet.",
        "pulls.html", "See pulls"));
    return list;
  }

  /** What is shown when nothing is listed. It is only calm when recalls could be matched against something. */
  function nothing(page) {
    if (!page.recalls)
      return M.empty("Recalls could not be matched.", "This does not mean nothing is affected. Check the recall list and supplier notices, and tell your administrator.",
        el("a", { class: "button", href: "recalls.html?view=all", text: "Open the recall list" }));
    if (page.setup.formulary !== true && page.setup.purchases !== true)
      return M.empty("Nothing can be matched yet.", "Upload your formulary or your purchases, so that recalls can be compared with what you stock.",
        el("a", { class: "button primary", href: "formulary.html", text: "Upload formulary" }));
    const report = page.freshness.newestReport;
    if (!report)
      return M.empty("No recall data is loaded.", "Nothing could be compared. Check supplier notices and tell your administrator.",
        el("a", { class: "button", href: "health.html", text: "Data health" }));
    const notes = [];
    if (page.freshness.stale) notes.push("The recall list has not been updated, so newer recalls may be missing.");
    if (page.openCases > 0) notes.push(`${count(page.openCases, "case")} still open.`);
    notes.push("Follow supplier notices too.");
    return el("div", {}, [
      el("p", { class: "calm", text: `Nothing needs action. Data as of ${report}.` }),
      el("p", { class: "muted", text: notes.join(" ") }),
    ]);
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

  function figure(href, label, value, sub) {
    return el("a", { class: "figure card", href }, [
      el("span", { class: "label", text: label }),
      el("span", { class: "value num", text: value === null ? "–" : M.int(value) }),
      el("span", { class: "sub", text: value === null ? "Not available" : sub }),
    ]);
  }

  function renderFigures(page) {
    const r = page.recalls, a = page.alerts, p = page.pulls;
    const classes = r ? r.byClass.filter(c => c.affected).map(c => `${M.int(c.affected)} ${c.classification}`).join(", ") : "";
    M.clear(figures).append(
      figure("recalls.html?answer=affected", "Recalls affecting you", r ? r.affected : null,
        r ? [classes, `${M.int(r.cannotTell)} cannot tell`].filter(Boolean).join(" · ") : ""),
      figure("alerts.html", "Open alerts", a ? a.open : null, a ? `${M.int(a.overdue)} overdue` : ""),
      figure("pulls.html", "Pulls waiting", p ? p.waiting : null, p ? `in ${count(p.units, "unit")}` : ""),
      figure("recalls.html#cases", "Open cases", page.openCases ?? null, "recall cases not closed"));
  }

  function renderNews(page) {
    const items = [];
    const early = page.earlyNotices;
    if (early) {
      if (early.count === 0) items.push(el("li", { text: "No early notices from the FDA in the last 7 days." }));
      else {
        items.push(el("li", {}, el("strong", { text: `${count(early.count, "early notice")} in the last 7 days, not yet classified` })));
        for (const n of early.latest) {
          // only web addresses are linked: the text comes from a feed
          const title = /^https?:\/\//i.test(n.link) ? el("a", { href: n.link, target: "_blank", rel: "noopener", text: n.title }) : n.title;
          items.push(el("li", {}, [title, " ", el("span", { class: "small muted" }, [n.company ? `${n.company} · ` : "", n.publishedAt ? M.ago(n.publishedAt) : ""])]));
        }
      }
    }
    if (page.shortages !== undefined && page.shortages !== null)
      items.push(el("li", {}, page.shortages === 0 ? "No drug on your formulary is listed as in shortage."
        : el("a", { href: "shortages.html", text: `${count(page.shortages, "drug")} on your formulary in shortage` })));
    if (page.freshness.newestReport)
      items.push(el("li", {}, [`Newest FDA recall report: ${page.freshness.newestReport}, `, M.ago(page.freshness.newestReport), "."]));
    M.clear(news).append(items.length ? el("ul", { class: "plain" }, items) : M.empty("Nothing new to show.", "Recall data has not been loaded yet."));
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

  function renderSignals(page) {
    signals.hidden = !page.signalsPublished;
    // the navigation lists the signal pages by the same answer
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
      const list = todo(page);
      // other work never hides that recalls could not be matched
      M.clear(actions).append(...[
        !page.recalls || !list.length ? nothing(page) : null,
        list.length ? el("ul", { class: "todo" }, list) : null,
        unbought(page),
      ].filter(Boolean));
      renderFigures(page);
      renderNews(page);
      renderSetup(page);
      renderSignals(page);
    } catch (e) {
      if (e.status === 401) return;
      // old answers must not stay on screen as if they were current
      freshness.textContent = "The page could not be loaded.";
      M.clear(actions).append(M.empty("What needs action is not known.", M.errorText(e),
        el("button", { type: "button", class: "primary", text: "Try again", onclick: load })));
      M.clear(figures);
      M.clear(news);
    }
  }

  document.getElementById("setup-dismiss").addEventListener("click", () => {
    localStorage.setItem(DISMISSED, "yes");
    setupBox.hidden = true;
    M.toast("The setup steps are hidden. Help explains each of them.");
  });

  signals.addEventListener("toggle", () => {
    const box = document.getElementById("signals-body");
    if (signals.open && !box.firstChild) SignalsToday.show(box);
  });

  // a tab left open overnight is read again when it is looked at
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && Date.now() - loadedAt > 5 * 60 * 1000) load();
  });
  window.addEventListener("online", load);

  // a hand scanner types into the focused field; on a touch screen this would only raise the keyboard
  if (window.matchMedia("(pointer: fine)").matches) document.getElementById("code").focus({ preventScroll: true });
  load();
})();
