// Bar chart of cases by quarter in inline SVG: all cases, with serious cases drawn over them in a darker
// step of the same rust. No library.
"use strict";

function barChart(svg, rows) {
  const NS = "http://www.w3.org/2000/svg";
  while (svg.firstChild) svg.removeChild(svg.firstChild);
  const width = 640, height = 220, left = 40, right = 10, top = 10, bottom = 28;
  svg.setAttribute("viewBox", `0 0 ${width} ${height}`);
  svg.setAttribute("role", "img");
  const node = (tag, attrs, text) => {
    const n = document.createElementNS(NS, tag);
    for (const [k, v] of Object.entries(attrs)) n.setAttribute(k, String(v));
    if (text !== undefined) n.textContent = text;
    svg.append(n);
    return n;
  };
  if (!rows || rows.length === 0) {
    node("text", { x: width / 2, y: height / 2, "text-anchor": "middle" }, "No reports by quarter");
    return svg;
  }
  const max = Math.max(1, ...rows.map(r => r.cases));
  const plotW = width - left - right, plotH = height - top - bottom;
  const slot = plotW / rows.length;
  const barW = Math.max(1, slot * 0.8);
  const y = v => top + plotH - (v / max) * plotH;
  for (const tick of [0, Math.round(max / 2), max]) {
    node("line", { x1: left, x2: width - right, y1: y(tick), y2: y(tick), stroke: "#e8e0d5" });
    node("text", { x: left - 4, y: y(tick) + 3, "text-anchor": "end" }, String(tick));
  }
  rows.forEach((r, i) => {
    const x = left + i * slot + (slot - barW) / 2;
    const all = node("rect", { class: "bar-cases", x, y: y(r.cases), width: barW, height: top + plotH - y(r.cases), fill: "#c98d76" });
    const tip = document.createElementNS(NS, "title");
    tip.textContent = `${r.quarter}: ${r.cases} cases, ${r.seriousCases} serious`;
    all.append(tip);
    const serious = node("rect", { class: "bar-serious", x, y: y(r.seriousCases), width: barW, height: top + plotH - y(r.seriousCases), fill: "#8a4630" });
    serious.append(tip.cloneNode(true));
    if (i % 4 === 0) node("text", { x: x + barW / 2, y: height - 10, "text-anchor": "middle" }, r.quarter);
  });
  return svg;
}
