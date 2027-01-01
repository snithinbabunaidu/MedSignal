"use strict";
(() => {
  const M = MedSignal, { el } = M;
  M.header("scan.html");

  const byId = id => document.getElementById(id);
  const form = byId("check-form");
  const codeInput = byId("code");
  const lotInput = byId("lot");
  const nameInput = byId("name");
  const result = byId("result");
  const announce = byId("announce");
  const historyList = byId("history");

  const GS = String.fromCharCode(29);
  const STORE = "medsignal.scans";
  const KEEP = 20;
  const SHOWN = 5;
  const WORDS = { affected: "Affected", cannot_tell: "Cannot tell", no_match: "No match found" };
  // drawn here: a triangle, a question mark and a lens. A "no match" is never shown as a tick.
  const SHAPES = {
    affected: "M12 3L2 21h20z M12 10v5 M12 18h.01",
    cannot_tell: "M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20z M9 9.5a3 3 0 1 1 4 2.8c-.7.3-1 .8-1 1.7 M12 17.5h.01",
    no_match: "M10.5 4a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13z M15.5 15.5L21 21",
  };
  const FIELDS = { code_info: "lot and code text", product_description: "product description" };

  // the newest check; an older answer that arrives late is not shown
  let turn = 0;

  function shape(answer) {
    const NS = "http://www.w3.org/2000/svg";
    const svg = document.createElementNS(NS, "svg");
    const path = document.createElementNS(NS, "path");
    for (const [key, value] of Object.entries({
      viewBox: "0 0 24 24", fill: "none", stroke: "currentColor", "stroke-width": "2",
      "stroke-linecap": "round", "stroke-linejoin": "round", "aria-hidden": "true",
    })) svg.setAttribute(key, value);
    path.setAttribute("d", SHAPES[answer]);
    svg.append(path);
    return svg;
  }

  const shown = text => text.split(GS).join(" ").trim();

  /** True for what a scanner types, so that a scan into the lot or name field is still a new package. */
  function looksLikeCode(text) {
    return text.includes(GS) || /^\](d2|d1|C1|C0|Q3|E0|e0)/.test(text) || /^\(01\)/.test(text)
      || /^01\d{14}/.test(text) || /^\d{12,14}$/.test(text) || /^\d{4,5}-\d{3,4}-\d{1,2}$/.test(text);
  }

  // ---------- the answer ----------

  function headline(data) {
    if (data.answer === "no_match") return data.asOf ? `No match found as of ${data.asOf}` : "No match found";
    return WORDS[data.answer];
  }

  function explain(data) {
    if (data.answer === "affected") return data.findings[0].why;
    if (data.answer === "cannot_tell") return data.needsLot ? "Enter the lot printed on the package." : data.findings[0].why;
    return data.findings.length ? data.findings[0].why : "No open recall was found for what was checked. This does not rule out a recall.";
  }

  function productName(data) {
    const p = data.product;
    if (!p) return data.item.name || data.item.ndcForms.map(f => f.product).filter(Boolean).join(" or ") || "Name not known";
    return [[p.brandName, p.genericName].filter(Boolean).join(" · "), p.strength, p.dosageForm, p.labeler].filter(Boolean).join(", ") || "Name not known";
  }

  function facts(data) {
    const item = data.item;
    const ndc = item.ndc
      ? item.ndcForms.find(f => f.ndc === item.ndc)?.dashed ?? item.ndc
      : item.ndcForms.map(f => f.dashed).join(" or ") || "not given";
    const lot = item.lot ?? (item.lotsPossible.length ? `unclear: ${item.lotsPossible.join(" or ")}` : "not given");
    const expiry = item.expiry ? `${item.expiry}${item.expired ? " (expired)" : ""}` : "not read";
    return el("dl", { class: "facts" }, [["Product", productName(data)], ["NDC", ndc], ["Lot", lot], ["Expiry", expiry]]
      .flatMap(([term, value]) => [el("dt", { text: term }), el("dd", { text: value })]));
  }

  function matched(evidence) {
    if (!evidence) return null;
    return el("p", { class: "words" }, [
      el("span", { class: "muted small", text: `The recall's ${FIELDS[evidence.field] ?? evidence.field}: ` }),
      evidence.before, el("mark", { text: evidence.found }), evidence.after,
    ]);
  }

  function finding(f, first, several) {
    const r = f.recall;
    const line = (term, value) => el("p", {}, [el("strong", { text: `${term}: ` }), value || "not given"]);
    const web = /^https?:\/\//i.test(r.sourceUrl || "");
    return el("article", { class: "finding" }, [
      el("h3", {}, [`Recall ${f.recallNumber}`, M.classBadge(r.classification)]),
      several ? el("p", {}, el("strong", { text: `${WORDS[f.answer]}: ${f.why}` })) : null,
      line("Reason", r.reason),
      line("Firm", r.firm),
      line("Reported", r.reportDate),
      matched(f.evidence),
      el("details", {}, [
        el("summary", { text: "Full recall text" }),
        line("Product", r.productText),
        line("Lots and codes", r.codeText),
      ]),
      web ? el("p", {}, el("a", { href: r.sourceUrl, target: "_blank", rel: "noopener noreferrer", text: "FDA record (opens in a new tab)" })) : null,
      el("p", {}, el("a", { class: first ? "next" : null, href: `case.html?recall=${encodeURIComponent(f.recallNumber)}`, text: "Open the recall case" })),
    ]);
  }

  /** The first few recalls; a name alone can meet dozens, which are drawn only when asked for. */
  function findings(data) {
    const several = data.findings.length > 1;
    const box = el("div", {}, data.findings.slice(0, SHOWN).map((f, i) => finding(f, i === 0, several)));
    const rest = data.findings.slice(SHOWN);
    if (rest.length) {
      const more = el("button", {
        type: "button", text: `Show ${rest.length} more recalls`,
        onclick: () => { more.remove(); box.append(...rest.map(f => finding(f, false, true))); },
      });
      box.append(more);
    }
    return box;
  }

  /** Asks for what is missing about this same package: its lot, or its drug name. */
  function followUp(data, asked) {
    const needsName = data.answer === "no_match" && !data.item.name && !data.product;
    if (!data.needsLot && !needsName) return null;
    const field = data.needsLot ? "lot" : "name";
    const input = el("input", { id: `follow-${field}`, type: "text", autocomplete: "off", spellcheck: "false", maxlength: "300" });
    return el("form", {
      class: "follow",
      onsubmit: event => {
        event.preventDefault();
        const value = input.value.trim();
        if (!value) { input.focus(); return; }
        if (looksLikeCode(value)) run({ code: value });
        else run({ ...asked, [field]: value });
      },
    }, [
      el("label", { for: `follow-${field}` }, [data.needsLot ? "Lot on this package" : "Drug name on this package", input]),
      el("button", { type: "submit", text: "Check again" }),
    ]);
  }

  function card(data, asked) {
    return el("section", { class: `scan-answer scan-answer-${data.answer}`, "aria-label": "Answer" }, [
      el("div", { class: "scan-answer-head" }, [
        shape(data.answer),
        el("div", {}, [el("h2", { text: headline(data) }), el("p", { text: explain(data) })]),
      ]),
      el("div", { class: "scan-answer-body" }, [
        followUp(data, asked),
        ...data.warnings.map(text => el("div", { class: "banner note" }, [el("strong", { text: "Note:" }), el("span", { text })])),
        facts(data),
        el("p", { class: "muted small", text: `Checked against ${M.int(data.openRecalls)} open recalls.` }),
        findings(data),
      ]),
    ]);
  }

  /** Why nothing was checked. It must never look like an answer. */
  function refused(title, hint, extra, asked) {
    announce.textContent = `Not checked. ${title}`;
    M.clear(result).append(el("div", { class: "banner error", role: "alert" }, el("div", {}, [
      el("p", {}, el("strong", { text: `Not checked. ${title}` })),
      hint ? el("p", { text: hint }) : null,
      extra ? el("p", { text: extra }) : null,
      asked ? el("button", { type: "button", text: "Try again", onclick: () => run(asked) }) : null,
    ])));
  }

  // ---------- one check ----------

  async function run(asked) {
    const mine = ++turn;
    const query = new URLSearchParams();
    for (const key of ["code", "lot", "name"]) if (asked[key]) query.set(key, asked[key]);
    for (const input of [codeInput, lotInput, nameInput]) input.value = "";
    codeInput.focus();
    announce.textContent = "";
    M.clear(result).append(el("div", { class: "banner note", text: "Checking…" }));

    let response, body = null;
    try {
      response = await fetch(`/api/check?${query}`, { headers: { Accept: "application/json" }, signal: AbortSignal.timeout(20000) });
      body = await response.json().catch(() => null);
    } catch (e) {
      if (mine === turn) refused("The server cannot be reached.", "Check the network and try again, or check this package by hand.", null, asked);
      return;
    }
    if (mine !== turn) return;
    if (response.status === 401) { location.href = "login.html?next=scan.html"; return; }
    if (!response.ok || !body) {
      const read = body && [body.lot ? `Lot read: ${body.lot}.` : "", body.expiry ? `Expiry read: ${body.expiry}.` : ""].join(" ").trim();
      refused(body?.error ?? `The server answered ${response.status}.`, body?.hint, read, response.status >= 500 ? asked : null);
      return;
    }
    M.clear(result).append(card(body, asked));
    announce.textContent = `${headline(body)}. ${productName(body)}.`;
    remember(body, asked);
    const follow = result.querySelector(".follow input");
    if (follow && body.needsLot) follow.focus();
    else codeInput.focus({ preventScroll: true });
    result.scrollIntoView({ block: "nearest" });
  }

  // ---------- this session ----------

  function history() {
    try { return JSON.parse(sessionStorage.getItem(STORE)) || []; } catch (e) { return []; }
  }

  function remember(data, asked) {
    const entry = {
      at: new Date().toLocaleTimeString(), asked, answer: data.answer, headline: headline(data),
      product: productName(data), lot: data.item.lot,
    };
    try { sessionStorage.setItem(STORE, JSON.stringify([entry, ...history()].slice(0, KEEP))); } catch (e) { /* storage off: the list stays as it was */ }
    showHistory();
  }

  function showHistory() {
    const entries = history();
    M.clear(historyList);
    if (entries.length === 0) {
      historyList.append(el("li", { class: "muted small", text: "Nothing checked yet." }));
      return;
    }
    historyList.append(...entries.map(e => el("li", {}, el("button", { type: "button", onclick: () => run(e.asked), "aria-label": `Check again: ${e.headline}, ${e.product}` }, [
      el("span", { class: "muted", text: e.at }),
      el("strong", { text: e.headline }),
      el("span", { text: e.product }),
      el("span", { class: "muted", text: e.lot ? `lot ${e.lot}` : shown(e.asked.code || e.asked.name || "") }),
    ]))));
  }

  // ---------- input ----------

  form.addEventListener("submit", event => {
    event.preventDefault();
    let code = codeInput.value, lot = lotInput.value.trim(), name = nameInput.value.trim();
    // a scan that landed in another field is a new package: nothing typed before belongs to it
    const stray = [lot, name].find(looksLikeCode);
    if (stray) { code = stray; lot = ""; name = ""; }
    if (!code.trim() && !name) {
      refused(lot ? "A lot alone cannot be checked." : "Nothing was entered.", "Scan the package, or type its NDC or the drug name.");
      codeInput.focus();
      return;
    }
    run({ code, lot, name });
  });

  document.addEventListener("keydown", event => {
    const field = event.target instanceof HTMLInputElement || event.target instanceof HTMLTextAreaElement || event.target instanceof HTMLSelectElement;
    // many scanners type the barcode's separator as Ctrl+]
    if (field && event.ctrlKey && (event.key === "]" || event.code === "BracketRight") && event.target.closest("main")) {
      event.preventDefault();
      event.target.setRangeText(GS, event.target.selectionStart, event.target.selectionEnd, "end");
      return;
    }
    // a scan with the focus elsewhere still goes into the code field
    if (!field && event.key.length === 1 && event.key !== " " && !event.ctrlKey && !event.metaKey && !event.altKey) codeInput.focus();
  });

  // ---------- camera ----------

  const startButton = byId("camera-start");
  const note = byId("camera-note");
  const camera = byId("camera");
  const video = byId("video");
  let stream = null;

  function say(text) {
    note.textContent = text;
    note.hidden = false;
  }

  function stopCamera() {
    stream?.getTracks().forEach(track => track.stop());
    stream = null;
    video.srcObject = null;
    camera.hidden = true;
    startButton.disabled = false;
  }

  async function watch(detector, own) {
    if (stream !== own) return;
    let found = [];
    try { found = await detector.detect(video); } catch (e) { found = []; }
    if (stream !== own) return;
    const value = found[0]?.rawValue;
    if (value) {
      stopCamera();
      run({ code: value, lot: lotInput.value.trim(), name: nameInput.value.trim() });
    } else setTimeout(() => watch(detector, own), 200);
  }

  async function setUpCamera() {
    const other = " Use a scanner or type the code.";
    if (!window.isSecureContext) { say("The camera is off because this page is not on HTTPS." + other); return; }
    if (!("BarcodeDetector" in window) || !navigator.mediaDevices?.getUserMedia) { say("This browser cannot read barcodes with the camera." + other); return; }
    let formats = [];
    try {
      const supported = await BarcodeDetector.getSupportedFormats();
      formats = ["data_matrix", "code_128", "ean_13", "upc_a", "qr_code"].filter(f => supported.includes(f));
    } catch (e) { formats = []; }
    if (formats.length === 0) { say("This browser cannot read barcodes with the camera." + other); return; }
    const detector = new BarcodeDetector({ formats });
    startButton.hidden = false;
    startButton.addEventListener("click", async () => {
      startButton.disabled = true;
      note.hidden = true;
      try {
        stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: "environment" }, audio: false });
        video.srcObject = stream;
        camera.hidden = false;
        await video.play();
        watch(detector, stream);
      } catch (e) {
        stopCamera();
        say("The camera could not be started. Allow it in the browser, or use a scanner or type the code.");
      }
    });
    byId("camera-stop").addEventListener("click", () => { stopCamera(); codeInput.focus(); });
    window.addEventListener("pagehide", stopCamera);
  }

  showHistory();
  setUpCamera();
  const params = new URLSearchParams(location.search);
  const asked = { code: params.get("code") || "", lot: params.get("lot") || "", name: params.get("name") || "" };
  if (asked.code || asked.name) run(asked);
  else codeInput.focus();
})();
