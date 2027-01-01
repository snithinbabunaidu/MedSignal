"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("recalls.html");
  const number = new URLSearchParams(location.search).get("recall") || "";
  const api = `/api/cases/${encodeURIComponent(number)}`;
  const form = document.getElementById("step-form");
  const step = document.getElementById("step");
  const assessment = document.getElementById("assessment");
  const note = document.getElementById("note");
  const box = document.getElementById("step-error");
  const history = document.querySelector("#history tbody");
  let current = null;

  const dashed = n => n.kind === "ndc11" ? `${n.code.slice(0, 5)}-${n.code.slice(5, 9)}-${n.code.slice(9)}`
    : n.kind === "ndc9" ? `${n.code.slice(0, 5)}-${n.code.slice(5)}` : n.code;

  function showRecall(r) {
    document.getElementById("title").textContent = r.recallNumber;
    document.getElementById("lead").textContent = [r.classification, r.status, r.firm, `reported ${r.reportDate}`].filter(Boolean).join(" · ");
    const fact = (name, text) => el("p", { class: "small" }, [el("strong", { text: `${name}: ` }), text]);
    const lots = r.allLots ? "The recall says all lots. " : r.lotRange ? "The recall gives a range of lots: the list shows its ends. " : "";
    M.clear(document.getElementById("recall")).append(
      fact("Reason", r.reason ?? "–"),
      fact("NDCs read", r.ndcs.map(dashed).join(", ") || "none"),
      fact("Lots read", `${lots}${r.lots.join(", ") || "none"}`),
      fact("Product text", r.productText ?? "–"),
      fact("Code text", r.codeText || "–"),
      r.sourceUrl ? el("p", { class: "small" }, el("a", { href: r.sourceUrl, target: "_blank", rel: "noopener", text: "FDA record" })) : null);
  }

  function showFields() {
    document.getElementById("assessment-field").hidden = step.value !== "assess";
    note.required = step.value === "close" && current.closeNeedsNote;
    note.placeholder = note.required ? "Say why: nothing is recorded as pulled" : "";
  }

  function show(detail) {
    current = detail;
    showRecall(detail.recall);
    M.clear(step).append(...detail.allowed.map(s => el("option", { value: s, text: detail.closed ? "Assess again (reopens the case)" : CaseWords.ACTIONS[s] })));
    // after an assessment the next thing is usually an action, not another assessment
    if (detail.allowed.length > 1) step.value = detail.allowed[1];
    showFields();
    M.clear(history);
    if (detail.events.length === 0) history.append(el("tr", {}, el("td", { colspan: 4, class: "muted", text: "Nothing recorded yet. Start by assessing the recall." })));
    else history.append(...detail.events.map(e => el("tr", {}, [
      el("td", {}, e.step === "assess" ? CaseWords.badge(e.assessment, false) : CaseWords.STEPS[e.step] ?? e.step),
      el("td", { text: e.note ?? "–" }),
      el("td", { text: e.user }),
      el("td", { class: "num nowrap", text: M.when(e.at) }),
    ])));
  }

  function refused(message) {
    M.clear(box).append(el("div", { class: "banner error", role: "alert", text: message }));
  }

  step.addEventListener("change", showFields);

  form.addEventListener("submit", async event => {
    event.preventDefault();
    M.clear(box);
    const user = M.currentUser();
    if (!user) { refused("Enter your name at the top right first: it is recorded with each step."); return; }
    const button = form.querySelector("button");
    button.disabled = true;
    try {
      const detail = await M.postJson(`${api}/steps`, { step: step.value, assessment: step.value === "assess" ? assessment.value : null, note: note.value || null, user });
      note.value = "";
      show(detail);
    } catch (e) { refused(e.message); } finally { button.disabled = false; }
  });

  (async () => {
    try { show(await M.getJson(api)); } catch (e) {
      document.getElementById("title").textContent = number || "No recall given";
      form.querySelector("button").disabled = true;
      M.showError(e);
    }
  })();
})();
