// The AI reader's findings beside what the rules found, and the pharmacist's answer (drug.js), and the mark
// that the lists of signals show (signals.js, today.js).
// The AI changes nothing by itself: a pharmacist's answer is recorded, and the signal stays as it is.
"use strict";

const AiReader = (() => {
  const M = MedSignal, { el } = M;

  // without the code: "Adverse reactions"
  const section = loinc => (loinc ? M.sectionName(loinc).replace(/ \([^)]*\)$/, "") : "the label");
  const answerWords = decision => (decision === "confirm" ? "it is on the label" : "it is not on the label");
  const versionWords = x => (x.version === null || x.version === undefined ? "–" : String(x.version));

  /** True when the AI and the rules looked at the same label. With no label used by the rules, nothing to compare. */
  const sameLabel = (x, s) => !s.decidingSetId || (x.setId === s.decidingSetId && x.version === s.decidingVersion);

  /** One sentence on how the two compare for this reaction. */
  function headline(f) {
    switch (f.comparison) {
      case "ai_only":
        // a denial is not a mention: it must never read as "the AI found it on the label"
        return f.negated
          ? `Not found by the rules. The AI read a sentence in ${section(f.loinc)} as saying this did not occur. That is a denial, not a warning of it. Check the passage.`
          : `Not found by the rules. The AI found it in ${section(f.loinc)}. Confirm before relying on it.`;
      case "rules_only":
        return "The rules found this on the label but the AI did not. Check the passage.";
      case "negation_differs":
        return f.negated
          ? "The rules read this as stated on the label. The AI reads the sentence as ruling it out. Check the passage."
          : "The rules read the sentence as ruling this out. The AI reads it as stated on the label. Check the passage.";
      case "both":
        return f.negated
          ? "The rules and the AI both found it, only in a sentence that rules it out."
          : "The rules and the AI both found it on the label.";
      default:
        return "The rules and the AI differ. Check the passage.";
    }
  }

  /**
   * Where the AI's quote stands in the passage. The pipeline publishes the quote itself as the passage, with
   * its positions in the label section; positions inside a longer passage work too. Null when neither fits.
   */
  function quoteRange(text, start, end) {
    if (!Number.isInteger(start) || !Number.isInteger(end) || start < 0 || start >= end) return null;
    if (end - start === text.length) return [0, text.length];
    return end <= text.length ? [start, end] : null;
  }

  /** The text with each place that names the reaction emphasised, to find it in a long list. */
  function naming(text, term) {
    const escaped = term.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    // splitting on a captured pattern puts the matches at the odd places
    return text.split(new RegExp(`(${escaped})`, "i")).map((part, i) => (i % 2 ? el("strong", { class: "ai-term", text: part }) : part));
  }

  /** The passage as text, with the AI's quote inside <mark>. */
  function quoteBlock(passage, start, end, label, term) {
    const text = String(passage);
    const range = quoteRange(text, start, end);
    const block = el("blockquote", { class: "passage ai-passage", tabindex: "0", "aria-label": label },
      range
        ? [text.slice(0, range[0]), el("mark", {}, naming(text.slice(range[0], range[1]), term)), text.slice(range[1])]
        : naming(text, term));
    return { block, fits: range !== null };
  }

  /** What has to be said about how much of the label was read, when it was not all of it. */
  function gaps(label, s) {
    if (s.labeledStatus === "no_label") return null;
    if (!label || label.state === "none") return "The AI has not read this drug's label yet.";
    const r = label.read;
    if (label.state === "part") {
      const failed = r.sectionsFailed > 0 ? ` ${M.int(r.sectionsFailed)} could not be read.` : "";
      return `The AI has read only ${M.int(r.sectionsRead)} of ${M.int(r.sectionsTotal)} sections of this label.${failed} It may have missed something.`;
    }
    return null;
  }

  /** What the AI column says when there is no finding for the reaction. Silence is never shown as agreement. */
  function silence(label, s) {
    if (s.labeledStatus === "no_label") return "There is no reference label, so the AI had nothing to read.";
    if (!label || label.state === "none") return "The AI has not read this drug's label yet, so there is no second reading.";
    const r = label.read;
    if (!sameLabel(r, s)) {
      return `The AI read version ${versionWords(r)} of the label and the rules used version ${versionWords({ version: s.decidingVersion })}. The two cannot be compared.`;
    }
    if (label.state === "part") return "The AI has no finding for this reaction, but it has not read the whole label. This is not agreement.";
    if (s.labeledStatus !== "unlabeled") return "The AI has no finding for this reaction. Do not read this as agreement.";
    const dropped = r.quotesMissing > 0
      ? ` ${M.int(r.quotesMissing)} of its quotes for this drug ${r.quotesMissing === 1 ? "was" : "were"} not found in the label and left out.`
      : "";
    return `The AI read all ${M.int(r.sectionsTotal)} sections of this label and did not report this reaction.${dropped}`;
  }

  function aiColumn(reading, s, view, rulesPassage) {
    const box = el("section", { class: "ai-side", "aria-label": "The AI reader" }, el("h3", { text: "The AI reader" }));
    const gap = gaps(reading.label, s);
    if (!view) {
      box.append(el("p", { class: "ai-headline", text: silence(reading.label, s) }));
      if (gap && reading.label && reading.label.state === "part") box.append(el("p", { class: "ai-warning", text: gap }));
      return box;
    }
    const f = view.finding;
    box.append(el("p", { class: "ai-headline", text: headline(f) }));
    if (gap) box.append(el("p", { class: "ai-warning", text: gap }));
    if (!sameLabel(f, s)) {
      box.append(el("p", { class: "ai-warning", text: `The AI read version ${versionWords(f)} of the label; the rules used version ${versionWords({ version: s.decidingVersion })}.` }));
    }
    // where only the rules found it the AI has no quote; their passage is repeated only when it differs
    if (f.passage && !(f.comparison === "rules_only" && f.passage === rulesPassage)) {
      const found = f.comparison !== "rules_only";
      const { block, fits } = quoteBlock(f.passage, found ? f.startOffset : null, found ? f.endOffset : null,
        found ? "The AI's quote from the label" : "Label passage to check", f.term);
      box.append(block);
      if (found && !fits) box.append(el("p", { class: "small muted", text: "The quoted words could not be marked in this passage." }));
    }
    box.append(el("dl", { class: "facts" }, [
      el("dt", { text: "Section" }), el("dd", { text: f.loinc ? M.sectionName(f.loinc) : "–" }),
      el("dt", { text: "Label version" }), el("dd", { text: versionWords(f) }),
      el("dt", { text: "Read (UTC)" }), el("dd", { text: M.when(f.readAt) }),
      el("dt", { text: "Model" }), el("dd", { text: `${f.model}, prompt version ${f.promptVersion}` }),
    ]));
    return box;
  }

  /** The decision box of a finding where the two differ. `onDecide(view, decision, note)` records the answer. */
  function decisionBox(view, onDecide) {
    const f = view.finding;
    const box = el("div", { class: "triage-box ai-decision" });
    const status = el("p", { class: "ai-standing", tabindex: "-1" });
    const done = view.standing;
    if (done) {
      status.textContent = `A pharmacist decided: ${answerWords(done.decision)}. By ${done.user}, ${M.when(done.decidedAt)} (UTC).`
        + (done.note ? ` Note: ${done.note}` : "");
    } else if (view.history.length > 0) {
      status.textContent = "An earlier decision was made on a different passage or label version. It does not cover this one. Nobody has decided this one yet.";
    } else {
      status.textContent = "Nobody has decided this yet.";
    }
    box.append(status);
    if (done && done.decision === "confirm") {
      box.append(el("p", { class: "small muted", text: "The signal is not removed. Use triage below to record what happens to it." }));
    }
    if (M.can("pharmacist")) {
      const note = el("textarea", { id: "ai-note", rows: "2", maxlength: "2000" });
      const button = (decision, text) => el("button", {
        type: "button", class: "secondary", "data-ai": decision, text,
        "aria-pressed": done ? String(done.decision === decision) : null,
        onclick: () => {
          box.querySelectorAll("button").forEach(b => { b.disabled = true; });
          onDecide(view, decision, note.value).finally(() => box.querySelectorAll("button").forEach(b => { b.disabled = false; }));
        },
      });
      box.append(el("p", { class: "ai-question", text: "Does the label say this reaction can happen?" }),
        el("label", { for: "ai-note", text: "Note (optional)" }), note,
        el("div", { class: "triage" }, [button("confirm", "It is on the label"), button("reject", "It is not")]));
    } else {
      box.append(el("p", { class: "small muted", text: "A pharmacist or an administrator can decide this." }));
    }
    if (view.history.length > 0) {
      box.append(el("details", {}, [
        el("summary", { text: `All decisions (${view.history.length})` }),
        el("ul", { class: "small" }, view.history.map(d => el("li", {
          text: `${answerWords(d.decision)}, ${M.when(d.decidedAt)} by ${d.user}, label version ${d.version}${d.note ? `. ${d.note}` : ""}`,
        }))),
      ]));
    }
    return box;
  }

  /**
   * Draws the comparison for one signal into `container`: `rules` (the nodes that show what the rules found)
   * on one side, the AI on the other, and the decision under both. `reading` is the answer of
   * /api/ai/drugs/{rxcui}. Returns the status line, to move focus to after an answer.
   */
  function render(container, rules, reading, s, rulesPassage, onDecide) {
    const view = reading.findings.find(v => v.finding.term === s.term) || null;
    const left = el("section", { class: "ai-side", "aria-label": "The rules" }, [el("h3", { text: "The rules" }), ...rules]);
    container.append(el("div", { class: "ai-compare" }, [left, aiColumn(reading, s, view, rulesPassage)]));
    if (view && view.finding.comparison !== "both") container.append(decisionBox(view, onDecide));
    for (const block of container.querySelectorAll(".ai-passage")) {
      const mark = block.querySelector(".ai-term") || block.querySelector("mark");
      if (mark) block.scrollTop = Math.max(0, mark.offsetTop - block.clientHeight / 3);
    }
    return container.querySelector(".ai-standing");
  }

  const MARKS = {
    waiting: { kind: "waiting", text: "AI: needs a check" },
    confirm: { kind: "on-label", text: "Pharmacist: on the label" },
    reject: { kind: "off-label", text: "Pharmacist: not on the label" },
  };

  /** The mark of a listed signal, a link to its evidence. `state` is `waiting` or the decision; null for none. */
  function mark(state, drug, rxcui, term) {
    const known = MARKS[state];
    if (!known) return null;
    const link = M.drugLink(rxcui, term, known.text);
    link.setAttribute("aria-label", `${known.text}: ${drug}, ${term}`);
    return el("span", { class: `ai-mark ${known.kind}` }, link);
  }

  return { render, mark };
})();
