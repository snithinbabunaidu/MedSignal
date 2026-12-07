// Shared helpers for every page: requests, safe DOM building, navigation, the disclaimer, the user name.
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
    ["health.html", "Pipeline health"],
  ];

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

  /** The header's name box: the saved name with a Change button, or a field to type one into. */
  function renderUser(editing) {
    const box = document.getElementById("user-box");
    if (!box) return;
    clear(box);
    const name = currentUser();
    if (name && !editing) {
      box.append(`Signed as ${name}`, el("button", { type: "button", onclick: () => renderUser(true), text: "Change" }));
      return;
    }
    const input = el("input", {
      id: "user-name", type: "text", value: name, placeholder: "Your name", "aria-label": "Your name, recorded with each triage decision",
    });
    const form = el("form", { onsubmit: e => { e.preventDefault(); saveUser(input.value); } }, [
      input, el("button", { type: "submit", text: "Save" }),
    ]);
    box.append(form);
  }

  function header(active) {
    const nav = el("nav", { "aria-label": "Main" },
      NAV.map(([href, label]) => el("a", { href, "aria-current": href === active ? "page" : null, text: label })));
    const top = el("header", { class: "top" }, [
      el("div", { class: "brand", text: "MedSignal" }),
      nav,
      el("div", { class: "user", id: "user-box" }),
    ]);
    document.body.prepend(top);
    renderUser();
  }

  function disclaimer() {
    return el("p", { class: "disclaimer", role: "note", text: DISCLAIMER });
  }

  function showError(error) {
    const main = document.querySelector("main");
    const message = error && error.status === 503
      ? "The serving database is not published yet. Run the pipeline and its publish step first."
      : `Something went wrong: ${error && error.message ? error.message : error}`;
    main.prepend(el("div", { class: "banner error", role: "alert", text: message }));
  }

  /** Posts a triage decision; resolves to the stored decision or null when cancelled. */
  async function triage(rxcui, term, decision, note) {
    const user = currentUser();
    if (!user) {
      renderUser(true);
      document.querySelector("main").prepend(el("div", { id: "name-needed", class: "banner error", role: "alert",
        text: "Enter your name at the top right first: it is recorded with each triage decision." }));
      document.getElementById("user-name")?.focus();
      return null;
    }
    return postJson("/api/triage", { rxcui, term, decision, note: note || null, user });
  }

  function badge(value, extraClass) {
    return el("span", { class: `badge ${extraClass || value}`, text: String(value).replace("_", " ") });
  }

  function fmt(value, digits) {
    if (value === null || value === undefined || Number.isNaN(value)) return "–";
    return Number(value).toFixed(digits);
  }

  function percent(value) {
    if (value === null || value === undefined) return "–";
    return `${Math.round(value * 100)}%`;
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
    triage, badge, fmt, percent, drugLink, sectionName, currentUser,
  };
})();
