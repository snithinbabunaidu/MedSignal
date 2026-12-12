// The charts of the Insights page, drawn by hand in SVG and HTML: columns, lines, ranked bars, a segmented
// bar and a table view for each. No library. Names and values are inserted as text, never as HTML.
"use strict";

const Charts = (() => {
  const M = MedSignal, { el } = M;
  const NS = "http://www.w3.org/2000/svg";

  function svgNode(tag, attrs, text) {
    const node = document.createElementNS(NS, tag);
    for (const [key, value] of Object.entries(attrs || {})) {
      if (value !== null && value !== undefined) node.setAttribute(key, String(value));
    }
    if (text !== undefined) node.textContent = text;
    return node;
  }

  /** Round axis ticks from 0 to at least `max`, about `count` of them. */
  function niceTicks(max, count) {
    const top = Math.max(1, max);
    const rough = top / Math.max(1, count);
    const power = Math.pow(10, Math.floor(Math.log10(rough)));
    const step = [1, 2, 2.5, 5, 10].map(m => m * power).find(s => s >= rough) || 10 * power;
    const whole = Math.max(1, Math.round(step));
    const ticks = [];
    for (let value = 0; value < top + whole; value += whole) ticks.push(value);
    return ticks;
  }

  /** One style per axis: short form when the axis reaches 10,000, full numbers under it. */
  function axisFormat(ticks) {
    const short = new Intl.NumberFormat("en-US", { notation: "compact", maximumFractionDigits: 1 });
    return ticks[ticks.length - 1] >= 10000 ? v => short.format(v) : v => M.int(v);
  }

  /** The hover and focus read-out of one plot. Rows are [name, value, colour or null]. */
  function tooltip(host) {
    const box = el("div", { class: "tooltip", role: "status", hidden: true });
    host.append(box);
    return {
      show(x, y, title, rows) {
        M.clear(box).append(el("div", { class: "t-title", text: title }));
        for (const [name, value, color] of rows) {
          const key = color ? el("span", { class: "t-key", style: `background:${color}` }) : null;
          box.append(el("div", { class: "t-row" }, [el("span", {}, [key, name]), el("strong", { text: value })]));
        }
        box.hidden = false;
        const left = Math.min(Math.max(0, x + 12), Math.max(0, host.clientWidth - box.offsetWidth));
        box.style.left = `${left}px`;
        box.style.top = `${Math.max(0, y - box.offsetHeight - 8)}px`;
      },
      hide() { box.hidden = true; },
    };
  }

  /** Draws now and again whenever the host changes width, so the chart always fits its card. */
  function responsive(host, draw) {
    let width = 0;
    const redraw = () => {
      const next = Math.floor(host.clientWidth);
      if (next === width || next === 0) return;
      width = next;
      draw(width);
    };
    redraw();
    if (typeof ResizeObserver === "function") new ResizeObserver(redraw).observe(host);
    return host;
  }

  function frame(host, width, height, description) {
    for (const old of host.querySelectorAll("svg, .tooltip")) old.remove();
    const svg = svgNode("svg", { viewBox: `0 0 ${width} ${height}`, height, role: "group", "aria-label": description });
    host.append(svg);
    return svg;
  }

  function yAxis(svg, ticks, y, left, right, format) {
    for (const tick of ticks) {
      svg.append(svgNode("line", { class: tick === 0 ? "baseline" : "gridline", x1: left, x2: right, y1: y(tick), y2: y(tick) }));
      svg.append(svgNode("text", { x: left - 6, y: y(tick) + 4, "text-anchor": "end" }, format(tick)));
    }
  }

  /** Which x labels to draw so that neighbours stay at least `gap` pixels apart; the last one is always drawn. */
  function labelSteps(count, slot, gap) {
    const every = Math.max(1, Math.ceil(gap / slot));
    return i => i % every === 0 && (count - 1 - i >= every || i === count - 1) || i === count - 1;
  }

  /**
   * A column chart of one series. `rows` are { label, value }; options: description, valueName, height,
   * context (a function of the row index that marks a bar as context, drawn in gray).
   */
  function columns(host, rows, options) {
    const opts = options || {};
    host.classList.add("plot");
    return responsive(host, width => {
      const height = opts.height || 240;
      const left = 48, right = 8, top = 12, bottom = 28;
      const svg = frame(host, width, height, opts.description || "Column chart");
      const tip = tooltip(host);
      const ticks = niceTicks(Math.max(...rows.map(r => r.value)), 4);
      const max = ticks[ticks.length - 1];
      const plotW = width - left - right, plotH = height - top - bottom;
      const y = v => top + plotH - (v / max) * plotH;
      const slot = plotW / rows.length;
      const barW = Math.max(1, Math.min(24, slot - 2));
      yAxis(svg, ticks, y, left, width - right, axisFormat(ticks));
      const wanted = labelSteps(rows.length, slot, opts.labelGap || 64);
      rows.forEach((r, i) => {
        const x = left + i * slot + (slot - barW) / 2;
        const barTop = y(r.value), base = y(0);
        const radius = Math.min(4, barW / 2, Math.max(0, base - barTop));
        const text = `${r.label}: ${M.int(r.value)} ${opts.valueName || ""}`.trim();
        const hit = svgNode("rect", { class: "hit", x: left + i * slot, y: top, width: slot, height: plotH, tabindex: 0, role: "img", "aria-label": text });
        const show = () => tip.show(x + barW / 2, barTop, r.label, [[opts.valueName || "Value", M.int(r.value), null]]);
        hit.addEventListener("pointerenter", show);
        hit.addEventListener("focus", show);
        hit.addEventListener("pointerleave", tip.hide);
        hit.addEventListener("blur", tip.hide);
        const bar = svgNode("path", {
          class: `col${opts.context && opts.context(i) ? " context" : ""}`, "pointer-events": "none",
          d: `M${x},${base}V${barTop + radius}Q${x},${barTop} ${x + radius},${barTop}H${x + barW - radius}Q${x + barW},${barTop} ${x + barW},${barTop + radius}V${base}Z`,
        });
        svg.append(hit, bar);
        if (wanted(i)) svg.append(svgNode("text", { x: x + barW / 2, y: height - 8, "text-anchor": i === rows.length - 1 ? "end" : "middle" }, r.label));
      });
    });
  }

  /**
   * A line chart on one axis. `labels` are the x positions in order; `series` are { name, color, values }.
   * The pointer or the arrow keys pick a position, and one read-out lists every series there.
   */
  function lines(host, labels, series, options) {
    const opts = options || {};
    host.classList.add("plot");
    return responsive(host, width => {
      const height = opts.height || 260;
      const left = 48, right = 14, top = 12, bottom = 28;
      const svg = frame(host, width, height, opts.description || "Line chart");
      const tip = tooltip(host);
      const ticks = niceTicks(Math.max(...series.flatMap(s => s.values)), 4);
      const max = ticks[ticks.length - 1];
      const plotW = width - left - right, plotH = height - top - bottom;
      const step = labels.length > 1 ? plotW / (labels.length - 1) : 0;
      const x = i => left + i * step;
      const y = v => top + plotH - (v / max) * plotH;
      yAxis(svg, ticks, y, left, width - right, axisFormat(ticks));
      const wanted = labelSteps(labels.length, Math.max(step, 0.01), opts.labelGap || 72);
      labels.forEach((label, i) => {
        if (wanted(i)) svg.append(svgNode("text", { x: x(i), y: height - 8, "text-anchor": i === labels.length - 1 ? "end" : i === 0 ? "start" : "middle" }, label));
      });
      const cross = svgNode("line", { class: "crosshair", y1: top, y2: top + plotH, visibility: "hidden" });
      svg.append(cross);
      for (const s of series) {
        svg.append(svgNode("path", { class: "series", pathLength: 1, stroke: s.color, d: s.values.map((v, i) => `${i === 0 ? "M" : "L"}${x(i).toFixed(1)},${y(v).toFixed(1)}`).join("") }));
      }
      const dots = series.map(s => svg.appendChild(svgNode("circle", { class: "dot", r: 5, fill: s.color, visibility: "hidden" })));
      const overlay = svgNode("rect", { class: "hit", x: left, y: top, width: plotW, height: plotH, tabindex: 0, role: "img",
        "aria-label": `${opts.description || "Line chart"}. Use the arrow keys to read each quarter.` });
      svg.append(overlay);
      let at = labels.length - 1;
      const pick = i => {
        at = Math.min(labels.length - 1, Math.max(0, i));
        cross.setAttribute("x1", x(at)); cross.setAttribute("x2", x(at)); cross.setAttribute("visibility", "visible");
        series.forEach((s, k) => {
          dots[k].setAttribute("cx", x(at)); dots[k].setAttribute("cy", y(s.values[at])); dots[k].setAttribute("visibility", "visible");
        });
        tip.show(x(at), top + 24, labels[at], series.map(s => [s.name, M.int(s.values[at]), s.color]));
      };
      const leave = () => {
        cross.setAttribute("visibility", "hidden");
        dots.forEach(d => d.setAttribute("visibility", "hidden"));
        tip.hide();
      };
      overlay.addEventListener("pointermove", e => {
        const box = svg.getBoundingClientRect();
        pick(Math.round(((e.clientX - box.left) * (width / box.width) - left) / (step || 1)));
      });
      overlay.addEventListener("pointerleave", leave);
      overlay.addEventListener("focus", () => pick(at));
      overlay.addEventListener("blur", leave);
      overlay.addEventListener("keydown", e => {
        if (e.key === "ArrowLeft") { pick(at - 1); e.preventDefault(); }
        if (e.key === "ArrowRight") { pick(at + 1); e.preventDefault(); }
        if (e.key === "Home") { pick(0); e.preventDefault(); }
        if (e.key === "End") { pick(labels.length - 1); e.preventDefault(); }
      });
    });
  }

  /** The legend of a line chart: a short stroke of each series colour beside its name. */
  function lineLegend(series) {
    return el("ul", { class: "legend lines" }, series.map(s => el("li", { style: `--key:${s.color}`, text: s.name })));
  }

  /**
   * Ranked horizontal bars in one hue, the value printed at the tip of each. `rows` are
   * { name, sub, href, value, title }; every bar is measured against the largest value.
   */
  function hbars(rows, options) {
    const opts = options || {};
    const max = Math.max(1, ...rows.map(r => r.value));
    return el("ol", { class: "hbars" }, rows.map(r => el("li", { title: r.title || null }, [
      el("span", { class: "name" }, [
        r.href ? el("a", { href: r.href, text: r.name }) : r.name,
        r.sub ? el("small", { text: r.sub }) : null,
      ]),
      el("span", { class: "track", "aria-hidden": "true" }, el("span", { class: "fill", style: `width:${(r.value / max * 100).toFixed(2)}%` })),
      el("span", { class: "value", text: (opts.format || M.int)(r.value) }),
    ])));
  }

  /**
   * One whole split into parts: a bar with a block per part, then the parts as a list with amount and share.
   * `parts` are { name, value, color, darkText }; a part at zero draws no block. `thin` drops the printed shares.
   */
  function segments(parts, options) {
    const opts = options || {};
    const total = parts.reduce((sum, p) => sum + p.value, 0);
    const share = p => (total === 0 ? 0 : p.value / total);
    const shareText = p => (total === 0 ? "–" : share(p) > 0 && share(p) < 0.001 ? "<0.1%" : `${(share(p) * 100).toFixed(1)}%`);
    const bar = el("div", { class: `segbar${opts.thin ? " thin" : ""}`, role: "img",
      "aria-label": parts.map(p => `${p.name}: ${M.int(p.value)} (${shareText(p)})`).join(", ") },
    parts.filter(p => p.value > 0).map(p => el("span", {
      class: `seg${p.darkText ? " dark-text" : ""}`, style: `--key:${p.color};flex:${p.value} 1 0`,
      title: `${p.name}: ${M.int(p.value)} (${shareText(p)})`,
      text: !opts.thin && share(p) >= 0.12 ? shareText(p) : "",
    })));
    const list = el("ul", { class: "parts" }, parts.map(p => el("li", { style: `--key:${p.color}` }, [
      el("span", { text: p.name }), el("span", { class: "amount", text: M.int(p.value) }), el("span", { class: "share", text: shareText(p) }),
    ])));
    return [bar, list];
  }

  /** A ratio against its whole: the sentence, the figure and a bar. */
  function meter(label, value, total) {
    const share = total > 0 ? value / total : 0;
    return el("div", { class: "meter-row" }, [
      el("div", { class: "meter-head" }, [el("span", { text: label }), el("strong", { text: `${M.int(value)} of ${M.int(total)} (${(share * 100).toFixed(1)}%)` })]),
      el("div", { class: "meter", "aria-hidden": "true" }, el("span", { style: `width:${(share * 100).toFixed(2)}%` })),
    ]);
  }

  /** The data of a chart as a table. `headers` are [text, isNumber]; `rows` are arrays of cell text or nodes. */
  function dataTable(headers, rows) {
    return el("div", { class: "table-wrap figure-table" }, el("table", {}, [
      el("thead", {}, el("tr", {}, headers.map(([text, num]) => el("th", { scope: "col", class: num ? "num" : null, text })))),
      el("tbody", {}, rows.map(cells => el("tr", {}, cells.map((cell, i) => el("td", { class: headers[i][1] ? "num" : null }, cell))))),
    ]));
  }

  /** A button that swaps a chart for its table and back; both nodes must already be in the page. */
  function viewToggle(chart, table) {
    table.hidden = true;
    const button = el("button", { type: "button", class: "view-toggle", "aria-pressed": "false", text: "Show table" });
    button.addEventListener("click", () => {
      const toTable = table.hidden;
      table.hidden = !toTable;
      chart.hidden = toTable;
      button.textContent = toTable ? "Show chart" : "Show table";
      button.setAttribute("aria-pressed", String(toTable));
    });
    return button;
  }

  return { columns, lines, lineLegend, hbars, segments, meter, dataTable, viewToggle, niceTicks };
})();
