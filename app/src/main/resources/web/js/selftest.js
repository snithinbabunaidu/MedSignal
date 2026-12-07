"use strict";
(() => {
  const out = document.getElementById("selftest");
  const results = [];
  function check(name, ok) {
    results.push(ok);
    const li = document.createElement("li");
    li.className = ok ? "pass" : "fail";
    li.textContent = `${ok ? "PASS" : "FAIL"} ${name}`;
    out.append(li);
  }
  const a = highlightRange("May cause pancreatitis.", 10, 22, "PANCREATITIS");
  check("offsets in range give the match", a.match === "pancreatitis" && a.before === "May cause " && a.after === ".");
  const b = highlightRange("May cause pancreatitis.", 40, 52, "pancreatitis");
  check("offsets out of range fall back to the text search", b.match === "pancreatitis" && b.before === "May cause ");
  const c = highlightRange("No rash.", 0, 3, "HEADACHE");
  check("an absent term gives an empty match and the whole passage", c.match === "" && c.before === "No rash." && c.after === "");
  check("escapeHtml escapes markup", MedSignal.escapeHtml("<script>") === "&lt;script&gt;");
  const block = highlightedPassage("<b>Rash</b> occurred.", null, null, "rash");
  check("a passage with <b> stays text", block.querySelector("b") === null && block.textContent === "<b>Rash</b> occurred.");
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  barChart(svg, [{ quarter: "2024Q1", cases: 3, seriousCases: 1 }, { quarter: "2024Q2", cases: 5, seriousCases: 2 }, { quarter: "2024Q3", cases: 1, seriousCases: 0 }]);
  check("barChart draws 3 bars plus 3 serious bars", svg.querySelectorAll("rect.bar-cases").length === 3 && svg.querySelectorAll("rect.bar-serious").length === 3);
  const summary = document.getElementById("summary");
  const passed = results.filter(Boolean).length;
  summary.textContent = `${passed} of ${results.length} passed`;
  summary.dataset.allPassed = String(passed === results.length);
})();
