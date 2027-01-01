"use strict";
(() => {
  const M = MedSignal, { el } = M;
  const body = document.querySelector("#case-list tbody");

  function row(c) {
    return el("tr", {}, [
      el("td", { class: "nowrap" }, [el("a", { href: CaseWords.link(c.recallNumber), text: c.recallNumber }), " ", c.classification ? M.classBadge(c.classification) : null]),
      el("td", {}, CaseWords.badge(c.assessment, c.closed)),
      el("td", { text: c.steps.map(s => CaseWords.STEPS[s] ?? s).join(", ") }),
      el("td", { class: "small", text: `${CaseWords.STEPS[c.lastStep] ?? c.lastStep} by ${c.lastUser}, ${M.when(c.lastAt)} UTC` }),
    ]);
  }

  document.getElementById("open-case").addEventListener("submit", event => {
    event.preventDefault();
    const number = document.getElementById("case-number").value.trim().toUpperCase();
    if (number) location.href = CaseWords.link(number);
  });

  (async () => {
    try {
      const cases = await M.getJson("/api/cases");
      if (cases.length === 0) body.append(el("tr", {}, el("td", { colspan: 4, class: "muted", text: "No case yet. Open one from a recall below, or by its number." })));
      else body.append(...cases.map(row));
    } catch (e) { M.showError(e); }
  })();
})();
