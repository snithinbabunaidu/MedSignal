"use strict";
(() => {
  const M = MedSignal, R = Report, { el } = M;
  M.header("reports.html");
  const input = id => document.getElementById(id);
  const body = document.querySelector("#cases tbody");

  const two = n => String(n).padStart(2, "0");
  const now = new Date();
  const today = `${now.getFullYear()}-${two(now.getMonth() + 1)}-${two(now.getDate())}`;
  // a committee usually meets about the month that has just ended
  const before = new Date(now.getFullYear(), now.getMonth() - 1, 1);
  input("month").value = `${before.getFullYear()}-${two(before.getMonth() + 1)}`;
  input("month").max = today.slice(0, 7);
  input("from").value = `${today.slice(0, 7)}-01`;
  input("to").value = today;

  input("packet-form").addEventListener("submit", event => {
    event.preventDefault();
    location.href = `packet.html?${new URLSearchParams({ month: input("month").value })}`;
  });

  input("activity-form").addEventListener("submit", event => {
    event.preventDefault();
    const from = input("from").value, to = input("to").value;
    const box = M.clear(input("activity-error"));
    if (from > to) {
      box.append(el("div", { class: "banner error", role: "alert", text: "The first day is after the last day." }));
      return;
    }
    location.href = `/api/reports/activity?${new URLSearchParams({ from, to, format: "csv" })}`;
  });

  input("record-form").addEventListener("submit", event => {
    event.preventDefault();
    const number = input("number").value.trim().toUpperCase();
    if (number) location.href = `report-recall.html?${new URLSearchParams({ recall: number })}`;
  });

  function row(c) {
    const href = `report-recall.html?${new URLSearchParams({ recall: c.recallNumber })}`;
    return el("tr", {}, [
      el("td", {}, [el("a", { href, text: `Record ${c.recallNumber}` }), " ", c.classification ? M.classBadge(c.classification) : null]),
      el("td", { text: c.assessment ? CaseWords.ASSESSMENTS[c.assessment] ?? c.assessment : "Not recorded" }),
      el("td", { text: c.closed ? "Closed" : "Open" }),
      el("td", { class: "small", text: `${CaseWords.STEPS[c.lastStep] ?? c.lastStep} by ${c.lastUser}, ${M.when(c.lastAt)}` }),
    ]);
  }

  const single = text => el("tr", {}, el("td", { colspan: 4, class: "muted", text }));

  async function load() {
    M.clear(input("case-error"));
    try {
      const cases = await M.getJson("/api/cases");
      M.clear(body).append(...(cases.length ? cases.map(row) : [single("No case yet. A case starts when a recall is assessed.")]));
    } catch (e) {
      M.clear(body).append(single("The cases could not be listed."));
      R.failed(input("case-error"), e, load);
    }
  }

  load();
})();
