// Shared helpers for every page: requests, safe DOM building, navigation, the disclaimer, the user name,
// icons, badges, empty states and number formats.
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

  const NAV = [
    ["index.html", "Today"],
    ["signals.html", "Signals"],
    ["recalls.html", "Recalls"],
    ["formulary.html", "Formulary"],
    ["insights.html", "Insights"],
    ["health.html", "Pipeline health"],
  ];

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
  };

  class HttpError extends Error {
    constructor(status, message) {
      super(message);
      this.status = status;
    }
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
      const detail = body && body.error ? body.error : `HTTP ${response.status}`;
      throw new HttpError(response.status, detail);
    }
    return body;
  }

  function getJson(path) {
    return request(path, { headers: { Accept: "application/json" } });
  }

  function postJson(path, payload) {
    return request(path, {
      method: "POST",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      body: JSON.stringify(payload),
    });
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
    for (const child of [].concat(children ?? [])) {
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
    return localStorage.getItem("medsignal.user") || "";
  }

  function saveUser(name) {
    const clean = (name || "").trim();
    if (clean) localStorage.setItem("medsignal.user", clean);
    else localStorage.removeItem("medsignal.user");
    if (clean) document.getElementById("name-needed")?.remove();
    renderUser();
  }

  function initials(name) {
    return name.split(/\s+/).filter(Boolean).slice(0, 2).map(part => part[0]).join("");
  }

  /** The header's name box: the saved name with a Change button, or a field to type one into. */
  function renderUser(editing) {
    const box = document.getElementById("user-box");
    if (!box) return;
    clear(box);
    const name = currentUser();
    if (name && !editing) {
      box.append(
        el("span", { class: "avatar", "aria-hidden": "true", text: initials(name) }),
        el("span", { class: "who" }, [el("span", { text: "Signed as" }), el("strong", { text: name })]),
        el("button", { type: "button", onclick: () => { renderUser(true); document.getElementById("user-name")?.focus(); }, text: "Change" }));
      return;
    }
    const input = el("input", {
      id: "user-name", type: "text", value: name, placeholder: "Your name", autocomplete: "name",
      "aria-label": "Your name, recorded with each triage decision",
    });
    const form = el("form", { onsubmit: e => { e.preventDefault(); saveUser(input.value); } }, [
      input, el("button", { type: "submit", text: "Save" }),
    ]);
    box.append(form);
  }

  function header(active) {
    const nav = el("nav", { "aria-label": "Main" },
      NAV.map(([href, label]) => el("a", { href, "aria-current": href === active ? "page" : null, text: label })));
    const brand = el("a", { class: "brand", href: "index.html", "aria-label": "MedSignal, medication safety signals: Today" }, [
      el("img", { class: "logo", src: "icons/medsignal.png", alt: "", width: "38", height: "38" }),
      el("span", {}, [el("span", { class: "name", text: "MedSignal" }), el("small", { text: "Medication safety signals" })]),
    ]);
    const top = el("header", { class: "top" }, [brand, nav, el("div", { class: "user", id: "user-box" })]);
    document.body.prepend(top);
    renderUser();
  }

  function disclaimer() {
    return el("p", { class: "disclaimer", role: "note" }, [icon("info"), el("span", { text: DISCLAIMER })]);
  }

  function showError(error) {
    const main = document.querySelector("main");
    const message = error && error.status === 503
      ? "The serving database is not published yet. Run the pipeline and its publish step first."
      : `Something went wrong: ${error && error.message ? error.message : error}`;
    main.prepend(el("div", { class: "banner error", role: "alert", text: message }));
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
    const user = currentUser();
    if (!user) {
      renderUser(true);
      document.getElementById("name-needed")?.remove();
      document.querySelector("main").prepend(el("div", { id: "name-needed", class: "banner error", role: "alert",
        text: "Enter your name at the top right first: it is recorded with each triage decision." }));
      document.getElementById("user-name")?.focus();
      return null;
    }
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

  function sectionName(code) {
    return SECTION_NAMES[code] ? `${SECTION_NAMES[code]} (${code})` : code;
  }

  return {
    DISCLAIMER, HttpError, getJson, postJson, escapeHtml, el, clear, header, disclaimer, showError,
    triage, reasonText, badge, classBadge, statusText, empty, tile, icon, fmt, percent, int, compact, when,
    drugLink, sectionName, currentUser,
  };
})();
