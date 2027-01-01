// Shared helpers for every page: requests, sign-in, safe DOM building, navigation, messages, icons, badges,
// empty states and number formats.
//
// For other pages (all on MedSignal):
//   header("page.html")      draws the header, skip link and sign-in menu; call it once.
//   me()                     promise of {name, username, role, signedIn}; a 401 goes to login.html?next=.
//   can("pharmacist")        true when the signed-in role may do it. Call after me() has resolved.
//   data-needs="pharmacist"  (or "admin") on any element hides it from lesser roles, no script needed.
//   currentUser()            the signed-in name ("" until known).
//   getJson, postJson        throw HttpError {status, message, body}.
//   errorText(error)         a plain sentence for any error (offline, 401, 403, 404, 503, other).
//   showError(error)         the same as a banner at the top of <main>.
//   toast(message, kind)     short message at the bottom; kind "error" stays until closed.
//   confirm({title, text, confirmLabel, danger})  promise of true or false, in a dialog.
//   answerBadge(answer, asOf)  "affected" | "cannot_tell" | "no_match" as icon and words.
//   ago(timestamp or date)   a <time> element with relative words; exact time on hover. Times are UTC.
"use strict";

const MedSignal = (() => {
  const DISCLAIMER = "Reports are not proof of cause. A signal is a prompt for review.";

  const SECTION_NAMES = {
    "34066-1": "Boxed warning",
    "43685-7": "Warnings and precautions",
    "34071-1": "Warnings",
    "42232-9": "Precautions",
    "34084-4": "Adverse reactions",
    "34073-7": "Drug interactions",
  };

  // [page, label, the role it needs, shown only when signals are published]
  const NAV = [
    ["index.html", "Home"],
    ["signals.html", "Signals", null, true],
    ["recalls.html", "Recalls"],
    ["alerts.html", "Alerts"],
    ["scan.html", "Check a package"],
    ["pulls.html", "Pulls"],
    ["shortages.html", "Shortages"],
    ["reports.html", "Reports"],
  ];

  const MORE = [
    ["purchases.html", "Purchases"],
    ["formulary.html", "Formulary"],
    ["insights.html", "Insights", null, true],
    ["health.html", "Data health"],
    ["admin.html", "Admin", "admin"],
    ["help.html", "Help"],
  ];

  const LEVELS = { viewer: 1, pharmacist: 2, admin: 3 };
  const ME_KEY = "medsignal.me";

  // what a stored status value reads as on a badge; a value not listed is shown as it is
  const STATUS_TEXT = {
    labeled: "On the label",
    unlabeled: "Not on the label",
    negated_only: "Only negated",
    no_label: "No reference label",
    open: "Open",
    review: "In review",
    escalate: "Escalated",
    dismiss: "Dismissed",
    reopened: "Reopened",
  };

  // 24 by 24 outline icons, drawn here so that no file is fetched from outside
  const ICONS = {
    pulse: "M3 12h4l2.5-7 4 14 2.5-7H21",
    pill: "M10.5 20.5a5 5 0 0 1-7-7l9-9a5 5 0 0 1 7 7z M8 8l8 8",
    tag: "M3 12V4h8l10 10-8 8z M7.5 8.5h.01",
    inbox: "M4 13l2-8h12l2 8v6H4z M4 13h5l1 2h4l1-2h5",
    database: "M4 6c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3z M4 6v6c0 1.7 3.6 3 8 3s8-1.3 8-3V6 M4 12v6c0 1.7 3.6 3 8 3s8-1.3 8-3v-6",
    calendar: "M5 5h14v15H5z M5 10h14 M9 3v4 M15 3v4",
    clock: "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z M12 7v5l3 2",
    check: "M5 12.5l4.5 4.5L19 7",
    info: "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z M12 11v5 M12 8h.01",
    alert: "M12 4L2.5 20h19z M12 10v4 M12 17h.01",
    shield: "M12 3l8 3v6c0 5-3.5 8-8 9-4.5-1-8-4-8-9V6z",
    trend: "M3 17l6-6 4 4 8-8 M15 7h6v6",
    layers: "M12 3l9 5-9 5-9-5z M3 13l9 5 9-5",
    flask: "M9 3h6 M10 3v6l-5 9a2 2 0 0 0 2 3h10a2 2 0 0 0 2-3l-5-9V3 M7.5 15h9",
    arrow: "M5 12h14 M13 6l6 6-6 6",
    question: "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z M9.5 9.5a2.5 2.5 0 1 1 3.5 2.3c-.7.3-1 .8-1 1.7 M12 17h.01",
    search: "M11 4a7 7 0 1 0 0 14 7 7 0 0 0 0-14z M16 16l4.5 4.5 M8 11h6",
    menu: "M4 7h16 M4 12h16 M4 17h16",
  };

  class HttpError extends Error {
    constructor(status, message, body) {
      super(message);
      this.status = status;
      this.body = body;
    }
  }

  const onLoginPage = () => location.pathname.endsWith("/login.html");

  function toLogin() {
    localStorage.removeItem(ME_KEY);
    const here = (location.pathname.split("/").pop() || "index.html") + location.search;
    location.replace(`login.html?${new URLSearchParams({ next: here })}`);
  }

  async function request(path, options) {
    let response;
    try {
      response = await fetch(path, options);
    } catch (e) {
      throw new HttpError(0, "The application server cannot be reached.");
    }
    const text = await response.text();
    let body = null;
    try { body = text ? JSON.parse(text) : null; } catch (e) { body = null; }
    if (!response.ok) {
      if (response.status === 401 && !onLoginPage()) toLogin();
      const detail = body && body.error ? body.error : `HTTP ${response.status}`;
      throw new HttpError(response.status, detail, body);
    }
    return body;
  }

  // A page that refreshes itself must not keep a session open on an unattended computer: what it reads a
  // minute after the last touch, key or scan says so, and the server then does not count it as use.
  const ATTENDED_MS = 60 * 1000;
  let usedAt = Date.now();
  for (const event of ["pointerdown", "keydown", "wheel", "touchmove"])
    window.addEventListener(event, () => { usedAt = Date.now(); }, { passive: true, capture: true });

  function getJson(path) {
    const headers = { Accept: "application/json" };
    if (Date.now() - usedAt > ATTENDED_MS) headers["X-MedSignal-Background"] = "1";
    return request(path, { headers });
  }

  function postJson(path, payload) {
    return request(path, {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      body: JSON.stringify(payload),
    });
  }

  // ---------- who is signed in ----------

  function remembered() {
    try { return JSON.parse(localStorage.getItem(ME_KEY)); } catch (e) { return null; }
  }

  let identity = remembered();
  let asked = null;

  function known(person) {
    identity = person;
    if (person) {
      localStorage.setItem(ME_KEY, JSON.stringify(person));
      document.body.dataset.role = person.role;
    }
    return person;
  }

  /** The signed-in person, asked once for each page. */
  function me() {
    if (!asked) {
      asked = getJson("/api/auth/me")
        .then(person => {
          // signed in with a one-time password: nothing else works until it is changed
          if (person.mustChange && !onLoginPage()) location.replace("login.html?change=1");
          return person;
        })
        .then(person => known({ ...person, name: person.name || person.username, signedIn: true }))
        .catch(error => {
          // a server with no sign-in yet has no such route: work as one local person
          if (error.status === 404) return known({ name: "local user", role: "admin", signedIn: false });
          if (error.status === 0 && identity) return known(identity);
          asked = null;
          throw error;
        });
    }
    return asked;
  }

  /** True when the signed-in role is `role` or above. The server checks every request too. */
  function can(role) {
    return !!identity && (LEVELS[identity.role] || 0) >= (LEVELS[role] || 99);
  }

  async function signOut() {
    try { await postJson("/api/auth/logout", {}); } catch (e) {
      if (e.status !== 401) { toast(errorText(e), "error"); return; }
    }
    localStorage.removeItem(ME_KEY);
    location.assign("login.html");
  }

  function escapeHtml(s) {
    return String(s ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  /** Builds an element. Children are nodes or strings; strings become text nodes, never HTML. */
  function el(tag, attrs, children) {
    const node = document.createElement(tag);
    for (const [key, value] of Object.entries(attrs || {})) {
      if (value === null || value === undefined || value === false) continue;
      if (key === "class") node.className = value;
      else if (key === "text") node.textContent = value;
      else if (key.startsWith("on") && typeof value === "function") node.addEventListener(key.slice(2), value);
      else node.setAttribute(key, value === true ? "" : String(value));
    }
    for (const child of [children ?? []].flat(Infinity)) {
      if (child === null || child === undefined || child === false) continue;
      node.append(child instanceof Node ? child : document.createTextNode(String(child)));
    }
    return node;
  }

  function clear(node) {
    while (node.firstChild) node.removeChild(node.firstChild);
    return node;
  }

  /** One of the outline icons as an inline SVG; decorative, so hidden from screen readers. */
  function icon(name) {
    const NS = "http://www.w3.org/2000/svg";
    const svg = document.createElementNS(NS, "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("fill", "none");
    svg.setAttribute("stroke", "currentColor");
    svg.setAttribute("stroke-width", "1.8");
    svg.setAttribute("stroke-linecap", "round");
    svg.setAttribute("stroke-linejoin", "round");
    svg.setAttribute("aria-hidden", "true");
    const path = document.createElementNS(NS, "path");
    path.setAttribute("d", ICONS[name] || ICONS.info);
    svg.append(path);
    return svg;
  }

  function currentUser() {
    return identity ? identity.name : "";
  }

  function initials(name) {
    return name.split(/\s+/).filter(Boolean).slice(0, 2).map(part => part[0]).join("");
  }

  /** A button that opens and closes the element after it; Escape and a click elsewhere close it. */
  function disclosure(className, label, buttonClass, content) {
    const panel = el("div", { class: "drop" }, content);
    panel.hidden = true;
    const button = el("button", { type: "button", class: buttonClass, "aria-expanded": "false" }, label);
    const box = el("div", { class: className }, [button, panel]);
    const open = value => {
      panel.hidden = !value;
      button.setAttribute("aria-expanded", String(value));
    };
    button.addEventListener("click", () => open(panel.hidden));
    box.addEventListener("keydown", e => {
      if (e.key === "Escape" && !panel.hidden) { open(false); button.focus(); }
    });
    document.addEventListener("click", e => { if (!box.contains(e.target)) open(false); });
    box.addEventListener("focusout", e => { if (e.relatedTarget && !box.contains(e.relatedTarget)) open(false); });
    return box;
  }

  function renderUser(box) {
    clear(box);
    if (!identity) return;
    const label = [
      el("span", { class: "avatar", "aria-hidden": "true", text: initials(identity.name) }),
      el("span", { class: "who" }, [el("strong", { text: identity.name }), el("span", { text: identity.role })]),
    ];
    if (!identity.signedIn) { box.append(el("div", { class: "user-static" }, label)); return; }
    box.append(disclosure("user-menu", label, "user-button", [
      el("p", { class: "small muted", text: `Signed in as ${identity.name} (${identity.role})` }),
      el("a", { href: "login.html?change=1", text: "Change password" }),
      el("button", { type: "button", onclick: signOut, text: "Sign out" }),
    ]));
  }

  function navLink(active, [href, text, needs, signals]) {
    return el("a", {
      href, "aria-current": href === active ? "page" : null, "data-needs": needs,
      "data-signals": signals ? "" : null,
    }, [text, href === "alerts.html" ? el("span", { class: "count", id: "alert-count", hidden: true }) : null]);
  }

  async function alertCount() {
    let body;
    try { body = await getJson("/api/alerts/count"); } catch (e) { return; }
    const n = Number(typeof body === "number" ? body : body?.open ?? body?.count);
    const badgeNode = document.getElementById("alert-count");
    if (!badgeNode || !(n > 0)) return;
    badgeNode.hidden = false;
    clear(badgeNode).append(n > 99 ? "99+" : String(n), el("span", { class: "sr-only", text: " open alerts" }));
  }

  /** Signal pages are listed only when signals are published; asked once for each browser tab. */
  async function signalsPublished() {
    let value = sessionStorage.getItem("medsignal.signals");
    if (value === null) {
      try {
        const rows = await getJson("/api/signals?limit=1&queue=all");
        value = rows.length ? "yes" : "no";
      } catch (e) {
        if (e.status !== 503) return;
        value = "no";
      }
      sessionStorage.setItem("medsignal.signals", value);
    }
    if (value === "yes") document.body.dataset.signals = "yes";
  }

  function header(active) {
    const brand = el("a", { class: "brand", href: "index.html", "aria-label": "MedSignal: Home" }, [
      el("img", { class: "logo", src: "icons/medsignal.png", alt: "", width: "38", height: "38" }),
      el("span", {}, [el("span", { class: "name", text: "MedSignal" }), el("small", { text: "Pharmacy recall desk" })]),
    ]);
    const main = document.querySelector("main");
    const skip = el("a", { class: "skip", href: "#main", text: "Skip to content" });
    if (main) { main.id = main.id || "main"; main.tabIndex = -1; skip.href = `#${main.id}`; }
    if (onLoginPage()) {
      document.body.prepend(skip, el("header", { class: "top" }, [brand]));
      return;
    }
    const moreHas = MORE.some(([href]) => href === active);
    const more = disclosure("more", "More", moreHas ? "more-button current" : "more-button", MORE.map(item => navLink(active, item)));
    const nav = el("nav", { "aria-label": "Main", id: "main-nav" }, [...NAV.map(item => navLink(active, item)), more]);
    const toggle = el("button", {
      type: "button", class: "menu-button", "aria-expanded": "false", "aria-controls": "main-nav",
      onclick: () => {
        const open = nav.classList.toggle("open");
        toggle.setAttribute("aria-expanded", String(open));
      },
    }, [icon("menu"), "Menu"]);
    const user = el("div", { class: "user", id: "user-box" });
    document.body.prepend(skip, el("header", { class: "top" }, [brand, toggle, nav, user]));
    // pages of the signal list are shown as published while one of them is open
    if (["signals.html", "insights.html"].includes(active)) document.body.dataset.signals = "yes";
    if (identity) { document.body.dataset.role = identity.role; renderUser(user); }
    connection();
    me().then(() => { renderUser(user); alertCount(); signalsPublished(); }).catch(e => {
      if (e.status !== 401) showError(e);
    });
  }

  /** Says so while the browser has no network. */
  function connection() {
    const banner = el("div", { class: "offline", role: "status", text: "You are offline. What is shown may be out of date." });
    const show = () => { banner.hidden = navigator.onLine; };
    show();
    window.addEventListener("online", show);
    window.addEventListener("offline", show);
    document.querySelector("header.top")?.after(banner);
  }

  // ---------- messages ----------

  /** One plain sentence for an error: what happened and what to do next. */
  function errorText(error) {
    const status = error && error.status;
    if (status === 0 || !navigator.onLine) return "The server cannot be reached. Check your network, then try again.";
    if (status === 401) return "Your sign-in has ended. Sign in again.";
    if (status === 403) return "Your account is not allowed to do this. Ask a pharmacist or an administrator.";
    if (status === 404) return "This was not found. It may have been removed, or the address is wrong.";
    if (status === 503) return "This data has not been loaded yet. Ask your administrator to load it, then reload the page.";
    if (status >= 500) return "The server had a problem. Try again; if it happens again, tell your administrator.";
    return error && error.message ? error.message : String(error);
  }

  function toast(message, kind) {
    let stack = document.getElementById("toasts");
    if (!stack) {
      stack = el("div", { id: "toasts", class: "toasts", "aria-live": "polite" });
      document.body.append(stack);
    }
    const item = el("div", { class: `toast ${kind || ""}`, role: kind === "error" ? "alert" : null }, [
      icon(kind === "error" ? "alert" : "info"), el("span", { text: message }),
    ]);
    item.append(el("button", { type: "button", class: "link", "aria-label": "Close message", text: "Close", onclick: () => item.remove() }));
    stack.append(item);
    if (kind !== "error") setTimeout(() => item.remove(), 6000);
  }

  /** Asks before something is done. Resolves to true only when the confirm button is used. */
  function confirmDialog({ title, text, confirmLabel = "Confirm", cancelLabel = "Cancel", danger = false }) {
    return new Promise(resolve => {
      const dialog = el("dialog", { class: "confirm-dialog", "aria-labelledby": "confirm-title" });
      const cancel = el("button", { type: "button", text: cancelLabel, onclick: () => dialog.close() });
      dialog.append(
        el("h2", { id: "confirm-title", text: title }),
        text ? el("p", { text }) : "",
        el("div", { class: "dialog-actions" }, [
          cancel,
          el("button", { type: "button", class: danger ? "danger" : "primary", text: confirmLabel, onclick: () => dialog.close("ok") }),
        ]));
      dialog.addEventListener("close", () => { dialog.remove(); resolve(dialog.returnValue === "ok"); });
      document.body.append(dialog);
      dialog.showModal();
      cancel.focus();
    });
  }

  // the three answers; none is green and none is a tick
  const ANSWERS = {
    affected: ["alert", "Affected"],
    cannot_tell: ["question", "Cannot tell"],
    no_match: ["search", "No match found"],
  };

  function answerBadge(answer, asOf) {
    const key = ANSWERS[answer] ? answer : "cannot_tell";
    const [iconName, words] = ANSWERS[key];
    const dated = key === "no_match" && asOf ? `${words} as of ${String(asOf).slice(0, 10)}` : words;
    return el("span", { class: `answer answer-${key}` }, [icon(iconName), el("span", { text: dated })]);
  }

  /** The answer for one purchase among several; an unknown answer reads "Cannot tell". */
  function itemAnswer(answer) {
    if (answer === "affected") return badge("Affected", "class-i");
    return answer === "no_match" ? badge("Lot not named", "neutral") : badge("Cannot tell", "class-ii");
  }

  const relative = new Intl.RelativeTimeFormat("en", { numeric: "auto" });

  /** Relative words for a stored time (UTC) or date; the exact value is shown on hover and read out. */
  function ago(value) {
    if (!value) return el("span", { text: "–" });
    const text = String(value);
    const dateOnly = /^\d{4}-\d{2}-\d{2}$/.test(text);
    const zoned = /Z$|[+-]\d{2}:?\d{2}$/.test(text);
    const time = new Date(dateOnly ? `${text}T00:00:00` : zoned ? text : `${text}Z`);
    if (Number.isNaN(time.getTime())) return el("span", { text });
    let words;
    if (dateOnly) {
      const today = new Date();
      today.setHours(0, 0, 0, 0);
      const days = Math.round((time - today) / 86400000);
      words = Math.abs(days) < 60 ? relative.format(days, "day") : text;
    } else {
      const seconds = Math.round((time - Date.now()) / 1000);
      const size = Math.abs(seconds);
      words = size < 60 ? "just now"
        : size < 3600 ? relative.format(Math.round(seconds / 60), "minute")
        : size < 86400 ? relative.format(Math.round(seconds / 3600), "hour")
        : size < 86400 * 60 ? relative.format(Math.round(seconds / 86400), "day")
        : text.slice(0, 10);
    }
    const exact = dateOnly ? text : `${time.toLocaleString()} (your time)`;
    return el("time", { datetime: dateOnly ? text : time.toISOString(), title: exact, text: words });
  }

  function disclaimer() {
    return el("p", { class: "disclaimer", role: "note" }, [icon("info"), el("span", { text: DISCLAIMER })]);
  }

  function showError(error) {
    const main = document.querySelector("main");
    if (!main || (error && error.status === 401)) return;
    const message = errorText(error);
    if ([...main.querySelectorAll(".banner.error[data-message]")].some(b => b.dataset.message === message)) return;
    main.prepend(el("div", { class: "banner error", role: "alert", "data-message": message }, [
      el("span", { text: message }),
      el("button", { type: "button", class: "link", text: "Reload page", onclick: () => location.reload() }),
    ]));
  }

  const REASONS = {
    known_effect: "Known effect of the drug",
    explained_by_condition: "Explained by the condition treated",
    explained_by_other_drugs: "Explained by other drugs",
    duplicate_reports: "Duplicate reports",
    too_little_information: "Too little information",
    not_clinically_relevant: "Not clinically relevant",
    other: "Other (say why in the note)",
  };

  function reasonText(value) {
    return REASONS[value] ?? value;
  }

  /** Asks why a signal is dismissed; resolves to { reason, note } or null when cancelled. */
  function askReason(term, note) {
    return new Promise(resolve => {
      const select = el("select", { id: "dismiss-reason", required: "" },
        [el("option", { value: "", text: "Choose a reason" }),
          ...Object.entries(REASONS).map(([value, text]) => el("option", { value, text }))]);
      const text = el("textarea", { id: "dismiss-note", rows: "2" });
      text.value = note || "";
      select.addEventListener("change", () => { text.required = select.value === "other"; });
      const dialog = el("dialog", { class: "dismiss-dialog", "aria-label": `Dismiss ${term}` });
      const cancel = el("button", { type: "button", text: "Cancel", onclick: () => dialog.close() });
      dialog.append(el("form", { method: "dialog", onsubmit: () => dialog.close("ok") }, [
        el("p", {}, el("strong", { text: `Dismiss ${term}` })),
        el("label", { for: "dismiss-reason", text: "Reason" }), select,
        el("label", { for: "dismiss-note", text: "Note" }), text,
        el("div", { class: "triage" }, [el("button", { type: "submit", text: "Dismiss" }), cancel]),
      ]));
      dialog.addEventListener("close", () => {
        dialog.remove();
        resolve(dialog.returnValue === "ok" ? { reason: select.value, note: text.value.trim() } : null);
      });
      document.body.append(dialog);
      dialog.showModal();
    });
  }

  /** Posts a triage decision; resolves to the stored decision or null when cancelled. */
  async function triage(rxcui, term, decision, note) {
    await me();
    const user = currentUser();
    let reason = null;
    if (decision === "dismiss") {
      const answer = await askReason(term, note);
      if (!answer) return null;
      ({ reason, note } = answer);
    }
    return postJson("/api/triage", { rxcui, term, decision, note: note || null, user, reason });
  }

  function statusText(value) {
    return STATUS_TEXT[value] ?? String(value).replace(/_/g, " ");
  }

  /** A status as text on a coloured pill. `extraClass` picks the colour when the value is not a class name. */
  function badge(value, extraClass) {
    return el("span", { class: `badge ${extraClass || value}`, text: statusText(value) });
  }

  /** A recall classification: Class I is the most serious and gets the strongest colour. */
  function classBadge(classification) {
    const tone = classification === "Class I" ? "class-i" : classification === "Class II" ? "class-ii" : "class-iii";
    return badge(classification, tone);
  }

  /** Why a table or panel has nothing to show. `action` is an optional node, such as a button. */
  function empty(title, detail, action) {
    return el("div", { class: "empty" }, [
      icon("info"),
      el("div", {}, [
        el("strong", { text: title }),
        detail ? el("p", { text: detail }) : null,
        action ? el("div", { class: "empty-action" }, action) : null,
      ]),
    ]);
  }

  /** A headline number with its label, a small icon and an optional line under it. */
  function tile(iconName, tint, label, value, sub) {
    const text = value === null || value === undefined ? "–" : String(value);
    return el("div", { class: "tile" }, [
      el("span", { class: `chip ${tint || ""}` }, icon(iconName)),
      el("div", { class: "body" }, [
        el("p", { class: "label", text: label }),
        el("p", { class: `value${/^[\d.,–%]+[KMB]?$/.test(text) ? "" : " text"}`, text }),
        sub ? el("p", { class: "sub", text: sub }) : null,
      ]),
    ]);
  }

  function fmt(value, digits) {
    if (value === null || value === undefined || Number.isNaN(value)) return "–";
    return Number(value).toFixed(digits);
  }

  function percent(value) {
    if (value === null || value === undefined) return "–";
    return `${Math.round(value * 100)}%`;
  }

  const wholeFormat = new Intl.NumberFormat("en-US", { maximumFractionDigits: 0 });
  const compactFormat = new Intl.NumberFormat("en-US", { notation: "compact", maximumFractionDigits: 1 });

  /** A count with thousands separators. */
  function int(value) {
    if (value === null || value === undefined || Number.isNaN(Number(value))) return "–";
    return wholeFormat.format(value);
  }

  /** A large count in short form, such as 16.5M; counts under 10,000 stay in full. */
  function compact(value) {
    if (value === null || value === undefined || Number.isNaN(Number(value))) return "–";
    return Math.abs(value) < 10000 ? wholeFormat.format(value) : compactFormat.format(value);
  }

  /** A stored timestamp as date and time to the minute, as stored, with no time zone change. */
  function when(text) {
    return text ? String(text).replace("T", " ").slice(0, 16) : "–";
  }

  function drugLink(rxcui, term, label) {
    const query = new URLSearchParams({ rxcui });
    if (term) query.set("term", term);
    return el("a", { href: `drug.html?${query}`, text: label });
  }

  /** The close reactions the label does state, under a reaction it was not found to state; null for none. */
  function closeNote(names) {
    if (!names || !names.length) return null;
    const shown = names.slice(0, 2).join(" and ");
    return el("span", { class: "close-note", title: "Close, not the same. Read the label before you decide.",
      text: `Label names ${shown}${names.length > 2 ? ` and ${names.length - 2} more` : ""}` });
  }

  function sectionName(code) {
    return SECTION_NAMES[code] ? `${SECTION_NAMES[code]} (${code})` : code;
  }

  return {
    DISCLAIMER, HttpError, getJson, postJson, escapeHtml, el, clear, header, disclaimer, showError,
    triage, reasonText, badge, classBadge, statusText, empty, tile, icon, fmt, percent, int, compact, when,
    drugLink, sectionName, closeNote, currentUser,
    me, can, signOut, errorText, toast, confirm: confirmDialog, answerBadge, itemAnswer, ago,
  };
})();
