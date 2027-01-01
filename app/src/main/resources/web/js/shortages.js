"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("shortages.html");

  const byId = id => document.getElementById(id);
  const params = new URLSearchParams(location.search);
  const recall = (params.get("recall") || "").trim();
  const ndc = (params.get("ndc") || "").trim();
  const name = (params.get("name") || "").trim();

  const day = text => text || "not given";

  function problem(error, retry) {
    const message = error && error.status === 0
      ? "The application server cannot be reached. Check the network, then try again."
      : `This could not be loaded: ${error && error.message ? error.message : error}`;
    M.clear(byId("error")).append(el("div", { class: "banner error", role: "alert" }, [
      el("span", { text: message }),
      retry ? el("button", { type: "button", text: "Try again", onclick: retry }) : null,
    ]));
  }

  const link = (href, text, external) =>
    el("a", { href, text, target: external ? "_blank" : null, rel: external ? "noopener" : null });

  const fact = (label, value) => value ? [el("dt", { text: label }), el("dd", { text: value })] : [];

  const alternativesFor = code => `shortages.html?ndc=${encodeURIComponent(code)}`;

  /* ---------- the shortage list ---------- */

  function shortageCard(s) {
    const tone = s.status === "Current" ? "class-i" : "class-ii";
    return el("article", { class: `panel item${s.onFormulary ? " ours" : ""}` }, [
      el("h2", { text: s.genericName }),
      el("p", { class: "tags" }, [
        M.badge(s.statusText, tone),
        s.availability ? el("span", { class: "small", text: `Availability: ${s.availability}` }) : null,
      ]),
      s.onFormulary ? el("p", { class: "ours-why", text: s.onFormulary }) : null,
      el("p", { class: "small", text: s.presentation || "Presentation not given" }),
      el("dl", { class: "facts" }, [
        ...fact("Company", s.company),
        ...fact("NDC", s.ndc),
        ...fact("Reason", s.reason),
        ...fact("Note from the list", s.relatedInfo),
        ...fact("First posted", s.firstPosted),
        ...fact("Last updated", s.updated),
        ...fact("Discontinued on", s.discontinued),
      ]),
      el("p", { class: "small links" }, [
        s.ndc ? link(alternativesFor(s.ndc), "Other products") : null,
        s.sourceUrl ? link(s.sourceUrl, "FDA record", true) : null,
      ]),
    ]);
  }

  function showList(data) {
    const box = M.clear(byId("list"));
    const asOf = byId("as-of");
    byId("count").textContent = data.loaded ? `${data.total} ${data.total === 1 ? "line" : "lines"}` : "";
    if (!data.loaded) {
      asOf.textContent = "";
      box.append(M.empty("The shortage list has not been loaded yet",
        "It is loaded from openFDA when background jobs are on. Until then nothing here can be checked."));
      return;
    }
    asOf.textContent = `Loaded ${M.when(data.asOf)} UTC` +
      (data.sourceUpdated ? ` · FDA list updated ${data.sourceUpdated}` : "") + " · Source: openFDA drug shortages";
    if (data.stale) {
      box.append(el("div", { class: "banner note", role: "status",
        text: "This list is more than two days old. Newer shortages may be missing." }));
    }
    const onlyOurs = byId("formulary").checked;
    if (onlyOurs && data.formularyLines === 0) {
      box.append(M.empty("No formulary is loaded", "Upload your formulary to see which shortages concern you.",
        link("formulary.html", "Go to Formulary")));
      return;
    }
    if (data.items.length === 0) {
      box.append(M.empty("No shortage lines found",
        "Nothing on the loaded FDA list matches these filters. The list does not cover every supply problem."));
      return;
    }
    box.append(el("div", { class: "cards" }, data.items.map(shortageCard)));
    if (data.leftOut > 0) {
      box.append(el("p", { class: "muted", text: `${data.leftOut} more lines are not shown. Search to narrow the list.` }));
    }
  }

  let asked = 0;

  async function loadList() {
    const mine = ++asked;
    const query = new URLSearchParams({
      q: byId("q").value.trim(),
      formulary: byId("formulary").checked,
      discontinued: byId("discontinued").checked,
    });
    if (!byId("list").firstChild) byId("list").append(el("p", { class: "muted", text: "Loading shortages…" }));
    try {
      const data = await M.getJson(`/api/shortages?${query}`);
      if (mine !== asked) return;
      M.clear(byId("error"));
      showList(data);
    } catch (e) {
      if (mine !== asked) return;
      M.clear(byId("list"));
      byId("count").textContent = "";
      problem(e, loadList);
    }
  }

  function startList() {
    byId("list-view").hidden = false;
    let timer = null;
    byId("q").addEventListener("input", () => { clearTimeout(timer); timer = setTimeout(loadList, 300); });
    byId("formulary").addEventListener("change", loadList);
    byId("discontinued").addEventListener("change", loadList);
    byId("filters").addEventListener("submit", e => { e.preventDefault(); loadList(); });
    loadList();
  }

  /* ---------- other products ---------- */

  function recallMarks(marks, checked) {
    if (!checked) return el("p", { class: "small", text: "Recalls are not loaded, so this was not checked." });
    if (marks.length === 0) return el("p", { class: "small muted", text: "No open recall found by NDC" });
    return el("ul", { class: "plain marks" }, marks.map(m => el("li", {}, [
      M.badge("Open recall", "class-i"), " ",
      link(`case.html?recall=${encodeURIComponent(m.recallNumber)}`, m.recallNumber),
      el("span", { class: "small", text: ` ${m.classification}. ${m.why}` }),
    ])));
  }

  function shortageMark(s, checked) {
    if (!checked) return el("p", { class: "small", text: "The shortage list is not loaded, so this was not checked." });
    if (!s) return el("p", { class: "small muted", text: "Not on the loaded shortage list by NDC" });
    return el("p", {}, [
      M.badge(s.statusText, s.status === "Current" ? "class-i" : "class-ii"),
      s.availability ? el("span", { class: "small", text: ` Availability: ${s.availability}` }) : null,
    ]);
  }

  function productRow(p, data) {
    return el("li", { class: `product${p.recalls.length || p.shortage ? " marked" : ""}` }, [
      el("div", { class: "what" }, [
        el("strong", { class: "strength", text: p.strength || "Strength not given" }),
        el("span", { text: p.brandName || p.genericName || "Name not given" }),
        el("span", { class: "small muted num", text: `NDC ${p.productNdc}` }),
        el("span", { class: "small muted", text: [p.dosageForm, p.route].filter(Boolean).join(" · ") }),
      ]),
      el("div", { class: "state" }, [
        recallMarks(p.recalls, data.recallsChecked),
        shortageMark(p.shortage, data.shortagesAsOf),
      ]),
    ]);
  }

  function group(g, data) {
    const title = [g.ingredients, g.dosageForm, g.route].filter(Boolean).join(" · ");
    const parts = [el("h2", { text: title })];
    if (g.recalled.length > 0) {
      parts.push(el("div", { class: "source" }, [
        el("h3", { text: data.recall ? "Recalled product" : "Product looked from" }),
        el("p", { class: "small muted", text: g.recalled.map(p => p.maker).filter((m, i, all) => m && all.indexOf(m) === i).join(", ") }),
        el("ul", { class: "plain products" }, g.recalled.map(p => productRow(p, data))),
      ]));
    }
    if (g.shown === 0) {
      parts.push(M.empty("No other product found",
        "The directory lists no other product with the same ingredient, form and route. Other forms are not shown."));
    }
    for (const tier of g.tiers) {
      parts.push(el("h3", { class: "tier", text: tier.title }));
      for (const m of tier.makers) {
        parts.push(el("h4", { text: m.maker }), el("ul", { class: "plain products" }, m.products.map(p => productRow(p, data))));
      }
    }
    if (g.leftOut > 0) parts.push(el("p", { class: "muted", text: `${g.leftOut} more products are not shown.` }));
    if (g.listedAsOf) parts.push(el("p", { class: "muted small", text: `Directory read ${M.when(g.listedAsOf)} UTC` }));
    return el("section", { class: "panel section-gap" }, parts);
  }

  // a recall with no readable NDC is searched by name, and stays on screen
  let keepRecall = false;

  function showAlternatives(data) {
    keepRecall = Boolean(data.recall) && (data.groups.length === 0 || name !== "");
    const box = M.clear(byId("alternatives"));
    box.append(el("p", { class: "banner note advice", role: "note", text: data.note }));
    if (data.recall) {
      const r = data.recall;
      box.append(el("section", { class: "panel recalled" }, [
        el("h2", { text: `Recall ${r.recallNumber}` }),
        el("p", { class: "tags" }, [M.classBadge(r.classification), el("span", { text: `${r.status}${r.firm ? ` · ${r.firm}` : ""}` })]),
        r.reason ? el("p", { text: r.reason }) : null,
        r.productText ? el("p", { class: "small muted", text: r.productText }) : null,
        el("p", { class: "small links" }, [
          link(`case.html?recall=${encodeURIComponent(r.recallNumber)}`, "Open the recall case"),
          r.sourceUrl ? link(r.sourceUrl, "FDA record", true) : null,
        ]),
      ]));
    }
    for (const message of data.messages) box.append(el("div", { class: "banner note", role: "status", text: message }));
    if (data.openWithoutNdc.length > 0) {
      box.append(el("div", { class: "banner error", role: "status" }, el("div", {}, [
        el("strong", { text: "Open recalls that name this drug but give no NDC" }),
        el("p", { class: "small", text: "They cannot be matched to a product below. Read each one." }),
        recallMarks(data.openWithoutNdc, data.recallsChecked),
      ])));
    }
    box.append(...data.groups.map(g => group(g, data)));
  }

  async function loadAlternatives() {
    const query = new URLSearchParams();
    if (recall) query.set("recall", recall);
    if (ndc) query.set("ndc", ndc);
    if (name) query.set("name", name);
    M.clear(byId("error"));
    M.clear(byId("alternatives")).append(el("p", { class: "muted",
      text: "Looking up other products. This can take a few seconds…" }));
    try {
      showAlternatives(await M.getJson(`/api/alternatives?${query}`));
    } catch (e) {
      M.clear(byId("alternatives"));
      problem(e, loadAlternatives);
    }
  }

  function startAlternatives() {
    byId("alt-view").hidden = false;
    byId("back").hidden = false;
    byId("eyebrow").textContent = "Alternatives";
    byId("title").textContent = "Other products";
    byId("lead").textContent = recall ? `Same drug as in recall ${recall}.`
      : ndc ? `Same drug as NDC ${ndc}.` : `Products with the active ingredient "${name}".`;
    byId("name").value = name;
    loadAlternatives();
  }

  byId("name-form").addEventListener("submit", event => {
    event.preventDefault();
    const wanted = byId("name").value.trim();
    if (wanted.length < 3) { problem(new Error("Type three letters or more of the active ingredient.")); return; }
    const query = new URLSearchParams(keepRecall ? { recall, name: wanted } : { name: wanted });
    location.assign(`shortages.html?${query}`);
  });

  if (recall || ndc || name) startAlternatives();
  else startList();
})();
