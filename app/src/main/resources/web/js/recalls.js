"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("recalls.html");
  const byId = id => document.getElementById(id);
  const list = byId("list");
  const more = byId("more");
  const classSelect = byId("class");
  const search = byId("q");
  const tabs = [...document.querySelectorAll(".tabs button")];
  const PAGE = 50;
  const ITEMS = 4;

  const NOTES = {
    affected: "The recall matches something you bought, by product and lot, or by all lots.",
    cannot_tell: "Check these by hand. Read the recall text and compare it with your stock.",
    no_match: "You bought the product, but no lot you bought is among those the recall names. This is not a statement that stock is safe.",
  };

  // the tab of every FDA recall, from /api/recall-list; the others are the site's own, from /api/impact
  const EVERY = "Every open FDA recall, newest report first. Those matched to your records say so.";

  const params = new URLSearchParams(location.search);
  const asked = params.get("view") === "all" ? "all" : NOTES[params.get("answer")] ? params.get("answer") : null;
  let answer = asked || "affected";
  // until a tab is chosen, the first one that holds a recall is shown
  let chosen = Boolean(asked);
  let pages = 0;
  // the "cannot tell" recalls no purchase matches come last in /api/impact; they are read when the group opens
  const group = byId("not-bought");
  const groupList = byId("not-bought-list");
  const groupMore = byId("not-bought-more");
  let groupFrom = 0;
  let groupSize = 0;
  let groupShown = 0;
  search.value = params.get("q") || "";
  classSelect.value = params.get("class") || "";
  let shown = 0;
  let loads = 0;
  let cases = new Map();

  const count = (n, one) => `${M.int(n)} ${one}${n === 1 ? "" : "s"}`;
  const dashed = ndc => ndc && ndc.length === 11 ? `${ndc.slice(0, 5)}-${ndc.slice(5, 9)}-${ndc.slice(9)}` : ndc;

  function answerBadge(value, asOf) {
    if (value === "affected") return M.badge("Affected", "class-i");
    if (value === "cannot_tell") return M.badge("Cannot tell", "class-ii");
    return M.badge(`No match found as of ${asOf}`, "neutral");
  }

  function evidence(e) {
    if (!e) return null;
    const field = e.field === "product_description" ? "Product text" : "Code text";
    return el("p", { class: "small evidence" }, [el("strong", { text: `${field}: ` }), e.before, el("mark", { text: e.found }), e.after]);
  }

  function item(i) {
    const facts = [
      i.ndc ? `NDC ${dashed(i.ndc)}` : null,
      i.lot ? `lot ${i.lot}` : i.source === "purchase" ? "no lot recorded" : null,
      i.purchasedOn ? `last bought ${i.purchasedOn}` : i.source === "purchase" ? "no date recorded" : null,
      i.supplier,
    ].filter(Boolean).join(" · ");
    const words = i.source === "purchase" ? M.itemAnswer(i.answer) : null;
    return el("li", {}, [
      el("span", { class: "item-kind", text: i.source === "purchase" ? "Bought" : "Formulary" }),
      el("span", {}, [words, words ? " " : null, el("strong", { text: i.label }), facts ? el("span", { class: "muted", text: ` ${facts}` }) : null]),
    ]);
  }

  function items(row) {
    const all = row.recall.items;
    const first = el("ul", { class: "plain items small" }, all.slice(0, ITEMS).map(item));
    if (row.itemCount <= ITEMS) return [first];
    const rest = el("details", { class: "small" }, [
      el("summary", { text: `${M.int(row.itemCount - ITEMS)} more` }),
      el("ul", { class: "plain items" }, all.slice(ITEMS).map(item)),
      row.itemCount > all.length ? el("p", { class: "muted", text: `Showing ${M.int(all.length)} of ${M.int(row.itemCount)}.` }) : null,
    ]);
    return [first, rest];
  }

  /** The one action of a card: go to the case, opening it if there is none. */
  function action(number) {
    const known = cases.get(number);
    return el("p", { class: "card-action" }, [
      el("a", { class: "btn-link primary", href: CaseWords.link(number), text: known ? "See case" : "Open case" }),
      known ? CaseWords.badge(known.assessment, known.closed) : null,
    ]);
  }

  function card(row, asOf) {
    const r = row.recall;
    // the count of purchase lines is said with the item, not in the heading
    const name = r.items.length ? r.items[0].label.replace(/ \(\d+ purchase lines?[^()]*\)$/, "") : r.productText ?? r.recallNumber;
    const source = r.sourceUrl && /^https?:/i.test(r.sourceUrl)
      ? el("a", { href: r.sourceUrl, target: "_blank", rel: "noopener", text: `FDA record ${r.recallNumber}` }) : r.recallNumber;
    return el("article", { class: `card ${r.answer}` }, [
      el("div", { class: "card-head" }, [answerBadge(r.answer, asOf), M.classBadge(r.classification), el("h2", { text: name })]),
      el("p", { class: "why", text: r.why }),
      evidence(r.evidence),
      items(row),
      el("p", { class: "small", text: r.reason ? `Reason: ${r.reason}` : "No reason given." }),
      el("p", { class: "muted small" }, [[r.firm, `reported ${r.reportDate}`].filter(Boolean).join(" · "), " · ", source]),
      el("details", { class: "small" }, [el("summary", { text: "Product text" }), el("p", { text: r.productText ?? "–" })]),
      action(r.recallNumber),
    ]);
  }

  function uploadLink(text) {
    return el("a", { class: "btn-link primary", href: "purchases.html", text });
  }

  function notice(page) {
    const box = M.clear(byId("notice"));
    if (page.purchaseLines === 0 && page.formularyLines === 0) return;
    if (page.purchaseLines === 0) {
      box.append(el("div", { class: "banner note" }, el("p", {}, [
        "No purchase history is loaded, so no recall can be marked as affecting you. ",
        el("a", { href: "purchases.html", text: "Upload purchases" }), ".",
      ])));
    } else {
      box.append(el("p", { class: "muted small", text: `Checked on ${page.asOf} against ${count(page.purchaseLines, "purchase line")} (bought since ${page.cutoff} or undated) and ${count(page.formularyLines, "formulary line")}. Older purchases raise no match. A recall not listed here may still concern you: check supplier notices too.` }));
    }
  }

  function emptyState(page) {
    const filtered = classSelect.value || search.value.trim();
    if (page.purchaseLines === 0 && page.formularyLines === 0) {
      return M.empty("Nothing to check yet.",
        "Upload your wholesaler's purchase file. Then the open recalls that concern you are listed here.",
        [uploadLink("Upload purchases"), " ", el("a", { href: "formulary.html", text: "or upload a formulary" })]);
    }
    if (filtered) return M.empty("No recall matches these filters.", "Clear the search or choose another class.");
    return M.empty(`No recall under this answer as of ${page.asOf}.`, "This is not a statement that stock is safe. Check supplier notices too.");
  }

  function showTabs(page) {
    const totals = page.totals;
    for (const key of Object.keys(NOTES))
      byId(`n-${key}`).textContent = M.int(key === "cannot_tell" ? totals[key] - page.notBought : totals[key]);
    for (const tab of tabs) tab.setAttribute("aria-pressed", String(tab.dataset.answer === answer));
    if (answer === "all") { byId("tab-note").textContent = EVERY; return; }
    byId("tab-note").textContent = NOTES[answer];
  }

  function filtersInto(q) {
    if (classSelect.value) q.set("class", classSelect.value);
    if (search.value.trim()) q.set("q", search.value.trim());
    return q;
  }

  const query = offset => `/api/impact?${filtersInto(new URLSearchParams({ limit: PAGE, offset, answer }))}`;

  /** Keeps the tab, search and class in the address, so that it can be linked and reloaded. */
  function remember() {
    const q = filtersInto(new URLSearchParams(answer === "all" ? { view: "all" } : { answer }));
    history.replaceState(null, "", `recalls.html?${q}`);
  }

  /** A recall of the full list. No answer means it was not matched, not that it does not concern the site. */
  function everyCard(r, asOf) {
    const source = r.sourceUrl && /^https?:/i.test(r.sourceUrl)
      ? el("a", { href: r.sourceUrl, target: "_blank", rel: "noopener", text: `FDA record ${r.recallNumber}` }) : r.recallNumber;
    return el("article", { class: `card ${r.answer ?? ""}` }, [
      el("div", { class: "card-head" }, [
        r.answer ? answerBadge(r.answer, asOf) : M.badge("Not matched to your records", "neutral"),
        M.classBadge(r.classification),
        el("h2", { text: [r.recallNumber, r.firm].filter(Boolean).join(", ") }),
      ]),
      r.why ? el("p", { class: "why", text: r.why }) : null,
      el("p", { class: "small", text: r.product ?? "No product text." }),
      el("p", { class: "small", text: r.reason ? `Reason: ${r.reason}` : "No reason given." }),
      el("p", { class: "muted small" }, [`reported ${r.reportDate} · `, source]),
      action(r.recallNumber),
    ]);
  }

  /** The full list, a page at a time. The site's totals are read with it, for the other tabs. */
  async function loadEvery(append, current) {
    const next = append ? pages + 1 : 1;
    const [site, every] = await Promise.all([
      M.getJson(`/api/impact?${filtersInto(new URLSearchParams({ limit: 1, offset: 0 }))}`),
      M.getJson(`/api/recall-list?${filtersInto(new URLSearchParams({ view: "all", page: next, size: PAGE }))}`),
    ]);
    if (current !== loads) return;
    pages = next;
    showTabs(site);
    notice(site);
    if (!append) M.clear(list);
    if (every.total === 0)
      list.append(classSelect.value || search.value.trim()
        ? M.empty("No recall matches these filters.", "Clear the search or choose another class.")
        : M.empty("No open recall is loaded.", "Do not rely on this list. Tell your administrator."));
    list.append(...every.items.map(r => everyCard(r, site.asOf)));
    shown = (next - 1) * every.size + every.items.length;
    byId("n-all").textContent = M.int(every.total);
    byId("count").textContent = every.total ? `${M.int(shown)} of ${count(every.total, "recall")}` : "";
    more.hidden = shown >= every.total;
  }

  function failed(error) {
    const text = error.status === 503
      ? "The recalls are not loaded yet. Wait for the recall feed to run, then try again."
      : `The list could not be loaded. ${error.message}`;
    M.clear(byId("page-error")).append(el("div", { class: "banner error", role: "alert" }, el("div", {}, [
      el("p", { text }),
      el("button", { type: "button", text: "Try again", onclick: () => load(false) }),
    ])));
  }

  /** Sets up the closed group at the end of "cannot tell". */
  function showGroup(page) {
    groupSize = answer === "cannot_tell" ? page.notBought : 0;
    group.hidden = !groupSize;
    groupFrom = page.total - groupSize;
    groupShown = 0;
    M.clear(groupList);
    groupMore.hidden = true;
    byId("not-bought-summary").textContent = `On your formulary, not in your purchases: ${count(groupSize, "recall")}`;
    if (groupSize && group.open) loadGroup();
  }

  async function loadGroup() {
    const current = loads;
    groupMore.disabled = true;
    try {
      const page = await M.getJson(query(groupFrom + groupShown));
      if (current !== loads) return;
      groupList.append(...page.recalls.map(r => card(r, page.asOf)));
      groupShown += page.recalls.length;
      groupMore.hidden = groupShown >= groupSize;
    } catch (e) {
      if (current === loads) M.toast(M.errorText(e), "error");
    } finally { groupMore.disabled = false; }
  }

  group.addEventListener("toggle", () => { if (group.open && groupShown === 0 && groupSize) loadGroup(); });
  groupMore.addEventListener("click", loadGroup);

  /** `append` adds the next page; otherwise the list starts over. */
  async function load(append) {
    const current = ++loads;
    list.setAttribute("aria-busy", "true");
    more.disabled = true;
    M.clear(byId("page-error"));
    if (!append) { shown = 0; M.clear(list).append(el("p", { class: "muted", text: "Loading…" })); more.hidden = true; group.hidden = true; }
    try {
      // with nothing uploaded, the full list is the useful one
      if (!chosen) {
        const site = await M.getJson("/api/impact?limit=1");
        if (current !== loads) return;
        if (site.purchaseLines === 0 && site.formularyLines === 0) { answer = "all"; chosen = true; }
      }
      if (answer === "all") { await loadEvery(append, current); return; }
      let page = await M.getJson(query(shown));
      if (current !== loads) return;
      const other = Object.keys(NOTES).find(key => page.totals[key]);
      if (!chosen && page.total === 0 && other) {
        answer = other;
        page = await M.getJson(query(0));
        if (current !== loads) return;
      }
      chosen = true;
      showTabs(page);
      notice(page);
      if (!append) M.clear(list);
      // on "cannot tell" the list stops before the recalls that go into the closed group
      const main = page.total - (answer === "cannot_tell" ? page.notBought : 0);
      if (page.total === 0) list.append(emptyState(page));
      else if (main === 0) list.append(el("p", { class: "muted", text: "Every recall under this answer is in the group below." }));
      const rows = page.recalls.slice(0, Math.max(0, main - shown));
      list.append(...rows.map(r => card(r, page.asOf)));
      shown += rows.length;
      byId("count").textContent = main ? `${M.int(shown)} of ${count(main, "recall")}` : "";
      more.hidden = shown >= main;
      if (!append) {
        showGroup(page);
        if (location.hash === "#not-bought" && groupSize) { group.open = true; group.scrollIntoView(); }
      }
    } catch (e) {
      if (current !== loads) return;
      if (!append) M.clear(list);
      failed(e);
    } finally {
      if (current === loads) { list.setAttribute("aria-busy", "false"); more.disabled = false; }
    }
  }

  async function loadCases() {
    try { cases = new Map((await M.getJson("/api/cases")).map(c => [c.recallNumber, c])); } catch (e) { cases = new Map(); }
  }

  for (const tab of tabs) tab.addEventListener("click", () => {
    answer = tab.dataset.answer;
    chosen = true;
    remember();
    load(false);
  });
  const filtered = () => { if (chosen) remember(); load(false); };
  classSelect.addEventListener("change", filtered);
  let typing = null;
  search.addEventListener("input", () => {
    clearTimeout(typing);
    typing = setTimeout(filtered, 300);
  });
  byId("filters").addEventListener("submit", event => { event.preventDefault(); clearTimeout(typing); filtered(); });
  more.addEventListener("click", () => load(true));

  loadCases().then(() => load(false));
})();
