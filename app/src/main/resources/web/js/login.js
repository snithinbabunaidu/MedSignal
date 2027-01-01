// Sign in, first-run setup (the first admin) and changing your own password.
"use strict";

(() => {
  const M = MedSignal;

  // Only a page of this site, by name: no slash, backslash or colon can appear before the query.
  const NEXT_PAGE = /^[A-Za-z0-9_-]+\.html(\?[A-Za-z0-9_=&%.+-]*)?(#[A-Za-z0-9_-]*)?$/;

  const $ = id => document.getElementById(id);
  const params = new URLSearchParams(location.search);

  function nextPage() {
    const next = params.get("next") || "";
    return NEXT_PAGE.test(next) && !next.startsWith("login.html") ? next : "index.html";
  }

  // Not M.getJson: a 401 here is an answer to show, not a reason to come back to this page.
  async function call(path, payload) {
    let response;
    try {
      response = await fetch(path, payload === undefined
        ? { headers: { Accept: "application/json" } }
        : { method: "POST", headers: { "Content-Type": "application/json", Accept: "application/json" }, body: JSON.stringify(payload) });
    } catch (e) {
      return { status: 0, body: null };
    }
    let body = null;
    try { body = await response.json(); } catch (e) { body = null; }
    return { status: response.status, body };
  }

  function problem(result) {
    if (result.status === 0) return "The server cannot be reached. Check your connection and try again.";
    return result.body && result.body.error ? result.body.error : `Something went wrong (HTTP ${result.status}). Try again.`;
  }

  function say(text, tone) {
    const box = M.clear($("message"));
    if (text) box.append(M.el("p", { class: `banner ${tone || "error"}`, text }));
  }

  let codeNeeded = false;
  let mustChange = false;

  function show(mode) {
    const setup = mode === "setup";
    const change = mode === "change";
    $("title").textContent = setup ? "Create the first admin" : change ? "Change your password" : "Sign in";
    $("lead").textContent = setup
      ? "This is a new installation. The admin adds everyone else."
      : change ? (mustChange ? "You signed in with a one-time password. Choose your own to go on." : "Your other sessions will be signed out.") : "Use your own account. What you record carries your name.";
    const visible = { "code-field": setup && codeNeeded, "name-field": setup, "username-field": !change, "current-field": change, "confirm-field": setup || change, "password-help": setup || change };
    for (const [id, on] of Object.entries(visible)) $(id).hidden = !on;
    // a hidden field must not block the form
    $("name").required = setup;
    $("code").required = setup && codeNeeded;
    $("username").required = !change;
    $("current").required = change;
    $("confirm").required = setup || change;
    $("password").required = true;
    $("password").setAttribute("autocomplete", setup || change ? "new-password" : "current-password");
    $("password-label").textContent = change ? "New password" : "Password";
    $("submit").textContent = setup ? "Create admin and sign in" : change ? "Change password" : "Sign in";
    $("sign-form").hidden = false;
    const foot = M.clear($("foot"));
    if (change && !mustChange) foot.append(M.el("a", { href: "index.html", text: "Back to MedSignal" }));
    else if (!setup && !change) foot.append("Forgotten your password? Ask an admin to set a new one.");
    foot.hidden = setup || (change && mustChange);
    $(setup ? "name" : change ? "current" : "username").focus();
  }

  function payload(mode) {
    const password = $("password").value;
    if (mode === "change") return ["/api/auth/password", { current: $("current").value, password }];
    const sent = { username: $("username").value.trim(), password };
    if (mode === "setup") {
      const code = codeNeeded ? $("code").value : null;
      return ["/api/auth/setup", { ...sent, name: $("name").value.trim(), code }];
    }
    return ["/api/auth/login", sent];
  }

  let submitHandler = null;

  function wire(mode) {
    const form = $("sign-form");
    if (submitHandler) form.removeEventListener("submit", submitHandler);
    submitHandler = async event => {
      event.preventDefault();
      say("");
      if (mode !== "login" && $("password").value !== $("confirm").value) {
        say("The two passwords differ. Type them again.");
        $("confirm").focus();
        return;
      }
      const button = $("submit");
      button.disabled = true;
      const [path, sent] = payload(mode);
      const result = await call(path, sent);
      button.disabled = false;
      if (result.status === 200 || result.status === 201) {
        // the name box of older pages reads this
        if (result.body && result.body.name) localStorage.setItem("medsignal.user", result.body.name);
        if (mode === "change") {
          form.reset();
          if (mustChange) location.replace(nextPage());
          else say("Password changed.", "note");
        } else if (result.body && result.body.mustChange) {
          mustChange = true;
          form.reset();
          wire("change");
          show("change");
        } else location.replace(nextPage());
        return;
      }
      if (mode === "change" && result.status === 401) { location.replace("login.html?next=login.html"); return; }
      say(problem(result));
      // someone else finished the setup first
      if (mode === "setup" && result.status === 409) { wire("login"); show("login"); say(problem(result)); }
    };
    form.addEventListener("submit", submitHandler);
  }

  async function start() {
    $("retry").hidden = true;
    say("");
    $("lead").textContent = "Checking the server…";
    const setup = await call("/api/auth/setup");
    if (setup.status !== 200) {
      $("lead").textContent = "";
      say(problem(setup));
      $("retry").hidden = false;
      return;
    }
    codeNeeded = setup.body.codeNeeded === true;
    let mode = setup.body.needed ? "setup" : "login";
    if (mode === "login") {
      const me = await call("/api/auth/me");
      if (me.status === 200) {
        mustChange = me.body.mustChange === true;
        if (!mustChange && params.get("change") === null) { location.replace(nextPage()); return; }
        mode = "change";
      }
    }
    wire(mode);
    show(mode);
  }

  $("retry").addEventListener("click", start);
  $("show").addEventListener("change", () => {
    for (const id of ["password", "confirm", "current", "code"]) $(id).type = $("show").checked ? "text" : "password";
  });
  start();
})();
