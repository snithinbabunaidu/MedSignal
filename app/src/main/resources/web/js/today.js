// Two of the three questions of the home page, drawn from /api/home: the reactions reported but not found on
// the label, with the marks of js/ai.js, and what changed since yesterday. js/home.js draws the recalls and
// calls `Morning`.
"use strict";

const Morning = (() => {
  const M = MedSignal, { el } = M;

  const KINDS = {
    new_signal: "New signals",
    signal_labeled: "Signals now on the label",
    label_updated: "Label updates",
    recall_opened: "Recalls opened",
    recall_closed: "Recalls closed",
  };

  const count = (n, one, many) => `${M.int(n)} ${n === 1 ? one : many || `${one}s`}`;
  const answer = text => el("p", { class: "q-answer", text });

  // ---------- reported, but not found on the label ----------

  function signalRow(s) {
    const numbers = [count(s.reports, "report"), s.serious === undefined || s.serious === null ? null : `${M.int(s.serious)} serious`]
      .filter(Boolean).join(", ");
    return el("li", {}, [
      el("div", { class: "what" }, [
        el("strong", {}, [s.drug, ": ", s.reaction]),
        el("span", { class: "muted", text: `${numbers}.${s.why ? ` ${s.why}.` : ""}` }),
        M.closeNote(s.closeOnLabel),
        // a decision somebody made is said, so that the same row is not worked twice
        s.status === "open" ? null : el("span", { class: "marks" }, M.badge(s.status)),
        AiReader.mark(s.ai, s.drug, s.rxcui, s.term),
      ]),
      el("a", {
        class: "button", href: `drug.html?${new URLSearchParams({ rxcui: s.rxcui, term: s.term })}`,
        "aria-label": `Evidence for ${s.reaction}, ${s.drug}`, text: "Evidence",
      }),
    ]);
  }

  /** How old the reports are. An old set is said as loud as a warning: it cannot show what is new. */
  function ageLine(figures) {
    const end = quarterEnd(figures.newestQuarter);
    const updated = figures.dataDate ? `Worked out on ${figures.dataDate}` : "Worked out";
    const text = end ? `${updated} from FDA reports received up to ${end}.`
      : figures.dataDate ? `From the data update of ${figures.dataDate}.` : null;
    if (!figures.outdated) return text ? el("p", { class: "muted small", text }) : null;
    return el("p", { class: "ai-warning", text: `${text} FDA should have published newer reports since. Ask your administrator for newer signals.` });
  }

  /** "2026Q3" as "September 2026". */
  function quarterEnd(quarter) {
    const parts = /^(\d{4})Q([1-4])$/.exec(quarter || "");
    return parts ? `${["March", "June", "September", "December"][parts[2] - 1]} ${parts[1]}` : null;
  }

  /** What of the site's own drug list the signals say nothing about. */
  function listLine(list) {
    if (!list || (!list.missing && !list.ndcOnly)) return null;
    const more = list.missing - list.missingNames.length;
    return el("p", { class: "muted small" }, [
      list.missing ? `Not covered by the signals, so nothing is known about them: ${list.missingNames.join(", ")}${more > 0 ? ` and ${M.int(more)} more` : ""}. ` : null,
      list.ndcOnly ? `${count(list.ndcOnly, "line")} of your list ${list.ndcOnly === 1 ? "gives" : "give"} only an NDC and could not be matched.` : null,
    ]);
  }

  /** The list under the answer, or what to do when there is none. */
  function signalBody(figures) {
    if (!figures) return [el("p", { class: "muted", text: "Reload the page. If it happens again, tell your administrator." })];
    if (!figures.published)
      return [M.empty("This question cannot be answered yet.",
        "Ask your administrator to load a signals file, or to run the data pipeline, then reload this page. Recalls do not depend on it.",
        el("a", { class: "button", href: "health.html", text: "Data health" }))];
    if (!figures.compared)
      return [M.empty("No reaction could be compared with a label.",
        "Ask your administrator to publish the results of the label-reading step, then reload this page.",
        el("a", { class: "button", href: "health.html", text: "Data health" }))];
    if (figures.list && !figures.list.covered)
      return [listLine(figures.list), ageLine(figures)];
    return [
      figures.top.length ? el("ul", { class: "todo signal-rows" }, figures.top.map(signalRow)) : null,
      ageLine(figures),
      listLine(figures.list),
      M.disclaimer(),
    ];
  }

  /** What the AI reading says about the reactions the answer counts, so that the rules are not read alone. */
  function aiLine(figures) {
    const ai = figures && figures.ai;
    if (!ai) return null;
    return el("p", { class: ai.read && !ai.unchecked ? null : "ai-warning" }, [
      ai.line,
      ai.read ? [" ", el("a", { href: "signals.html?ai=check", text: "See every signal that needs a check" })] : null,
    ]);
  }

  function signals(box, page) {
    const figures = page.signals;
    M.clear(box).append(...[answer(page.answers.signals), aiLine(figures), ...signalBody(figures)].filter(Boolean));
    document.getElementById("all-signals").hidden = !(figures && figures.published);
  }

  // ---------- what changed since yesterday ----------

  function changeText(c) {
    switch (c.kind) {
      case "new_signal":
      case "signal_labeled": return [c.drug, c.reaction || c.key].filter(Boolean).join(": ");
      case "label_updated": return `${c.drug || c.key}: label version ${c.before ?? "–"} to ${c.after ?? "–"}`;
      case "recall_opened": return `Recall ${c.key} (${c.after ?? "open"})`;
      case "recall_closed": return `Recall ${c.key}: ${c.before ?? "–"} to ${c.after ?? "–"}`;
      default: return c.key;
    }
  }

  function changeItem(c) {
    const text = changeText(c);
    if (c.kind.startsWith("recall_"))
      return el("li", {}, el("a", { href: `case.html?${new URLSearchParams({ recall: c.key })}`, text }));
    const term = c.kind === "label_updated" ? null : c.key.split("|")[1];
    return el("li", {}, c.rxcui ? M.drugLink(c.rxcui, term, text) : text);
  }

  function part(title, children) {
    return el("div", { class: "change-part" }, [el("h3", { text: title }), children]);
  }

  /** What the newest data update found: signals, labels and the recalls it compared. */
  function dataPart(data, yesterday) {
    if (!data) return part("Data update", el("p", { text: "The change record could not be read." }));
    const groups = data.counts.map(({ kind, count: n }) => {
      const these = data.items.filter(c => c.kind === kind);
      return el("div", {}, [
        el("p", { class: "change-kind", text: `${KINDS[kind] || kind} (${M.int(n)})` }),
        el("ul", { class: "plain" }, these.map(changeItem)),
        n > these.length ? el("p", { class: "muted small", text: `and ${M.int(n - these.length)} more` }) : null,
      ]);
    });
    // an older update is not today's news: its list is there, closed
    const old = data.checked && data.checked < yesterday;
    return part("Data update", [
      el("p", { text: data.line }),
      !groups.length ? null : old ? el("details", {}, [el("summary", { text: "Show what it found" }), groups]) : groups,
    ]);
  }

  function recallPart(page, yesterday) {
    const news = page.recallNews;
    if (!news) return part("Recalls", el("p", { text: "New recalls could not be read. Check the recall list." }));
    const newest = page.freshness.newestReport;
    const checked = news.checked
      ? ["Last checked ", M.ago(news.checked), "."]
      : ["They have not been checked yet."];
    return part("Recalls", [
      el("p", {}, [
        news.count ? `${count(news.count, "new or reopened recall alert")} since ${yesterday}. ` : `No new or reopened recall alert since ${yesterday}. `,
        checked,
        newest ? ` FDA's newest recall report is ${newest}.` : "",
      ]),
      news.items.length ? el("ul", { class: "plain" }, news.items.map(r => el("li", {}, [
        el("span", { class: "marks" }, [r.answer ? M.answerBadge(r.answer) : null, M.classBadge(r.classification)]),
        el("a", { href: `case.html?${new URLSearchParams({ recall: r.recallNumber })}`, text: `${r.recallNumber}: ${r.what}` }),
        el("span", { class: "muted small block", text: r.title }),
      ]))) : null,
      news.count > news.items.length
        ? el("p", {}, el("a", { href: "alerts.html", text: `See all ${M.int(news.count)} in Alerts` })) : null,
    ]);
  }

  function noticeItem(n) {
    // only web addresses are linked: the text comes from a feed
    const title = /^https?:\/\//i.test(n.link) ? el("a", { href: n.link, target: "_blank", rel: "noopener", text: n.title }) : n.title;
    return el("li", {}, [title, " ", el("span", { class: "small muted" }, [n.company ? `${n.company} · ` : "", n.publishedAt ? M.ago(n.publishedAt) : ""])]);
  }

  function noticePart(page, yesterday) {
    const day = page.newNotices, week = page.earlyNotices;
    if (!day) return part("Early FDA notices", el("p", { text: "Early notices could not be read." }));
    const older = week ? ` ${count(week.count, "notice")} published in the last 7 days.` : "";
    return part("Early FDA notices", [
      el("p", { text: day.count
        ? `${count(day.count, "notice")} first seen since ${yesterday}, not yet classified.${older}`
        : `No new early notice since ${yesterday}.${older}` }),
      day.latest.length ? el("ul", { class: "plain" }, day.latest.map(noticeItem)) : null,
    ]);
  }

  function changes(box, page) {
    const yesterday = page.yesterday.slice(0, 10);
    M.clear(box).append(
      answer(page.answers.changes),
      dataPart(page.changes, yesterday),
      recallPart(page, yesterday),
      noticePart(page, yesterday));
  }

  return { signals, changes };
})();
