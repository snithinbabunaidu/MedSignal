"use strict";
(() => {
  const M = MedSignal, { el } = M;
  const section = document.getElementById("watched");
  const body = document.querySelector("#watched-recalls tbody");
  const note = document.getElementById("watched-note");
  const SHOWN = 300;

  const count = (n, one) => `${M.int(n)} ${one}${n === 1 ? "" : "s"}`;

  function evidence(r) {
    const q = r.quote;
    const field = q && q.field === "product_description" ? "Product text" : "Code text";
    return [
      el("p", { class: "muted small", text: r.why }),
      q ? el("p", { class: "small" }, [el("strong", { text: `${field}: ` }), q.before, el("mark", { text: q.found }), q.after])
        : el("p", { class: "small", text: r.productText ?? "–" }),
      el("details", {}, [
        el("summary", { class: "small", text: "Full recall text" }),
        el("p", { class: "small", text: r.productText ?? "–" }),
        el("p", { class: "small", text: r.codeText || "No code text." }),
      ]),
    ];
  }

  /** The case of a recall, or the way to open one. */
  function caseLink(r, cases) {
    const known = cases.get(r.recallNumber);
    return el("p", { class: "small" }, known
      ? [CaseWords.badge(known.assessment, known.closed), " ", el("a", { href: CaseWords.link(r.recallNumber), text: "See case" })]
      : el("a", { href: CaseWords.link(r.recallNumber), text: "Open case" }));
  }

  function row(r, cases) {
    const link = r.sourceUrl ? el("a", { href: r.sourceUrl, target: "_blank", rel: "noopener", text: r.recallNumber }) : r.recallNumber;
    return el("tr", {}, [
      el("td", { text: r.drugs.join(", ") }),
      el("td", {}, M.classBadge(r.classification)),
      el("td", {}, [
        el("p", { class: "nowrap" }, link),
        caseLink(r, cases),
        el("p", { class: "small", text: r.reason ?? "–" }),
        el("p", { class: "muted small", text: [r.firm, r.status, `reported ${r.reportDate}`].filter(Boolean).join(" · ") }),
      ]),
      el("td", {}, evidence(r)),
    ]);
  }

  /** With a formulary uploaded its recalls replace the fixed list; without one the page stays as it was. */
  async function load() {
    let answer;
    try { answer = await M.getJson("/api/watched"); } catch (e) {
      if (e.status !== 503) M.showError(e); // 503: recall texts are not published yet
      return;
    }
    if (answer.formularyLines === 0) return;
    document.getElementById("fixed").hidden = true;
    section.hidden = false;
    document.getElementById("lead").textContent = "Open recalls of the drugs on your formulary, the most serious first.";
    const ndcOnly = answer.ndcOnlyLines ? ` ${count(answer.ndcOnlyLines, "line")} of your formulary give only an NDC and cannot find those: add the drug name.` : "";
    note.textContent = `${count(answer.recalls.length, "recall")} for ${count(answer.formularyLines, "formulary line")}, out of ${M.int(answer.openRecalls)} open recalls. ` +
      `${M.int(answer.openWithoutNdc)} of the open recalls name no NDC.${ndcOnly} A recall not listed here may still concern you: check supplier notices too.`;
    if (answer.recalls.length === 0) body.append(el("tr", {}, el("td", { colspan: 4, class: "muted", text: "No open recall was found for your formulary." })));
    else {
      let cases = new Map();
      try { cases = new Map((await M.getJson("/api/cases")).map(c => [c.recallNumber, c])); } catch (e) { M.showError(e); }
      body.append(...answer.recalls.slice(0, SHOWN).map(r => row(r, cases)));
    }
    if (answer.recalls.length > SHOWN) note.textContent += ` Showing the first ${M.int(SHOWN)}.`;
  }

  load();
})();
