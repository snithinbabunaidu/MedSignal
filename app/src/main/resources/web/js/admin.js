// Users and the access record, for admins.
"use strict";

(() => {
  const M = MedSignal;
  const $ = id => document.getElementById(id);

  const ROLES = { viewer: "Viewer", pharmacist: "Pharmacist", admin: "Admin" };
  const ACTIONS = {
    sign_in: "Signed in",
    sign_in_failed: "Failed sign-in",
    sign_out: "Signed out",
    user_created: "User added",
    role_changed: "Role changed",
    user_disabled: "User disabled",
    user_enabled: "User enabled",
    password_reset: "Password reset",
    password_changed: "Password changed",
    admin_reset: "Admin recovered on the server",
    access_refused: "Access refused",
  };

  let myId = null;

  function say(text, tone) {
    const box = M.clear($("message"));
    if (text) box.append(M.el("p", { class: `banner ${tone || "note"}`, text }));
  }

  /** True when the failure was dealt with by leaving the page or hiding it. */
  function failed(error) {
    if (error.status === 401) { location.replace("login.html?next=admin.html"); return true; }
    if (error.status === 403 && $("content").hidden) { say("Only an admin can open this page.", "error"); return true; }
    say(error.message, "error");
    return false;
  }

  /** Asks before a change; resolves to true, or to the typed password, or null when cancelled. */
  function ask(title, text, wantsPassword, okText) {
    return new Promise(resolve => {
      const dialog = $("confirm-dialog");
      const password = $("reset-password");
      $("confirm-title").textContent = title;
      $("confirm-text").textContent = text;
      $("confirm-ok").textContent = okText;
      $("reset-field").hidden = !wantsPassword;
      password.value = "";
      password.required = wantsPassword;
      dialog.returnValue = "";
      dialog.addEventListener("close", () => {
        const ok = dialog.returnValue === "ok";
        resolve(ok ? (wantsPassword ? password.value : true) : null);
        password.value = "";
      }, { once: true });
      dialog.showModal();
    });
  }

  async function change(path, payload, done) {
    try {
      await M.postJson(path, payload);
      say(done);
    } catch (error) {
      failed(error);
    }
    await refresh();
  }

  function userRow(user) {
    const base = `/api/users/${encodeURIComponent(user.userId)}`;
    const role = M.el("select", { "aria-label": `Role of ${user.name}` },
      Object.entries(ROLES).map(([value, text]) => M.el("option", { value, text, selected: value === user.role })));
    role.addEventListener("change", async () => {
      const chosen = role.value;
      if (await ask("Change role", `Make ${user.name} a ${ROLES[chosen].toLowerCase()}?`, false, "Change role"))
        await change(`${base}/role`, { role: chosen }, `${user.name} is now a ${ROLES[chosen].toLowerCase()}.`);
      else role.value = user.role;
    });
    const toggle = M.el("button", {
      type: "button",
      text: user.disabled ? "Enable" : "Disable",
      disabled: user.userId === myId,
      "aria-label": `${user.disabled ? "Enable" : "Disable"} ${user.name}`,
      onclick: async () => {
        const verb = user.disabled ? "Enable" : "Disable";
        const text = user.disabled ? `${user.name} can sign in again.` : `${user.name} is signed out now and cannot sign in.`;
        if (await ask(`${verb} account`, text, false, verb))
          await change(`${base}/disabled`, { disabled: !user.disabled }, `${user.name} is ${user.disabled ? "enabled" : "disabled"}.`);
      },
    });
    const reset = M.el("button", {
      type: "button",
      text: "Reset password",
      "aria-label": `Reset the password of ${user.name}`,
      onclick: async () => {
        const password = await ask("Reset password", `${user.name} is signed out everywhere. Hand the new password over in person. They must choose their own at the next sign-in.`, true, "Set password");
        if (password) await change(`${base}/password`, { password }, `New password set for ${user.name}.`);
      },
    });
    return M.el("tr", { class: user.disabled ? "disabled-user" : "" }, [
      M.el("td", { "data-label": "Name" }, [
        M.el("strong", { text: user.name }),
        M.el("span", { class: "muted small block", text: user.userId === myId ? `${user.username} (you)` : user.username }),
      ]),
      M.el("td", { "data-label": "Role" }, role),
      M.el("td", { "data-label": "Status" }, M.el("span", { class: `badge ${user.disabled ? "fail" : "open"}`, text: user.disabled ? "Disabled" : "Active" })),
      M.el("td", { "data-label": "Actions" }, M.el("div", { class: "row-actions" }, [toggle, reset])),
    ]);
  }

  function eventRow(event) {
    const about = [event.subject, event.detail].filter(Boolean).join(" · ");
    return M.el("tr", {}, [
      M.el("td", { "data-label": "When (UTC)", class: "num nowrap", text: M.when(event.at) }),
      M.el("td", { "data-label": "What", text: ACTIONS[event.action] || event.action }),
      M.el("td", { "data-label": "Who", text: event.actor || "Not signed in" }),
      M.el("td", { "data-label": "About", text: about || "–" }),
    ]);
  }

  async function refresh() {
    try {
      const [users, audit] = await Promise.all([M.getJson("/api/users"), M.getJson("/api/audit?limit=100")]);
      M.clear(document.querySelector("#users tbody")).append(...users.users.map(userRow));
      const events = document.querySelector("#audit tbody");
      M.clear(events).append(...audit.events.map(eventRow));
      if (!audit.events.length) events.append(M.el("tr", {}, M.el("td", { colspan: "4", text: "Nothing recorded yet." })));
      $("content").hidden = false;
    } catch (error) {
      if (!failed(error) && $("content").hidden) {
        $("message").append(M.el("button", { type: "button", text: "Try again", onclick: () => { say("Loading…"); start(); } }));
      }
    }
  }

  $("add-form").addEventListener("submit", async event => {
    event.preventDefault();
    const button = $("add-submit");
    button.disabled = true;
    const name = $("new-name").value.trim();
    try {
      await M.postJson("/api/users", { name, username: $("new-username").value.trim(), role: $("new-role").value, password: $("new-password").value });
      $("add-form").reset();
      say(`${name} was added.`);
      await refresh();
    } catch (error) {
      failed(error);
      $("message").scrollIntoView({ block: "nearest" });
    }
    button.disabled = false;
  });

  async function start() {
    try {
      const me = await M.getJson("/api/auth/me");
      if (me.mustChange) { location.replace("login.html?change=1"); return; }
      myId = me.userId;
    } catch (error) {
      if (!failed(error)) $("message").append(M.el("button", { type: "button", text: "Try again", onclick: () => { say("Loading…"); start(); } }));
      return;
    }
    say("");
    await refresh();
  }

  M.header("admin.html");
  say("Loading…");
  start();
})();
