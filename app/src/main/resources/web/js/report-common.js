"use strict";
// what the recall record and the monthly packet share: document head, tables, errors and printing
const Report = (() => {
  const M = MedSignal, { el } = M;

  /** A value, or the words "Not recorded" set apart: a gap is shown, never left blank. */
  const value = v => v === null || v === undefined || v === ""
    ? el("span", { class: "missing", text: "Not recorded" }) : String(v);

  function head(title, stamp, extra) {
    const by = stamp.generatedBy || M.currentUser();
    return el("div", { class: "doc-head" }, [
      el("p", {}, el("strong", { text: stamp.siteName })),
      el("h1", { text: title }),
      el("p", { class: "small" }, ["Made ", stamp.generatedAt, " by ", value(by), ` · All times ${stamp.timeZone}`]),
      extra ? el("p", { class: "small", text: extra }) : null,
    ]);
  }

  /** A table whose header repeats on each printed page, with a line that says which document a loose page is from. */
  function table(context, columns, rows) {
    return el("div", { class: "table-wrap" }, el("table", {}, [
      el("thead", {}, [
        el("tr", { class: "print-only" }, el("th", { colspan: columns.length, text: context })),
        el("tr", {}, columns.map(c => el("th", { scope: "col", text: c }))),
      ]),
      el("tbody", {}, rows.map(cells => el("tr", {}, cells.map(c => el("td", {}, c))))),
    ]));
  }

  const section = (title, children) => el("section", {}, [el("h2", { text: title }), ...children]);

  const note = text => el("p", { class: "small", text });

  const signOff = () => el("div", { class: "print-only sign-off" }, [
    el("p", { text: "Reviewed by: ______________________    Signature: ______________________    Date: ____________" }),
  ]);

  /** A failed load, said plainly, with a way to try again. */
  function failed(box, error, retry) {
    const message = error && error.status === 0
      ? "The application server cannot be reached. Check the connection, then try again."
      : error && error.status === 503
        ? "The recall data is not loaded yet, so the document cannot be made."
        : `The document could not be made: ${error && error.message ? error.message : error}`;
    M.clear(box).append(
      el("div", { class: "banner error", role: "alert", text: message }),
      el("button", { type: "button", text: "Try again", onclick: retry }));
  }

  function printButton() {
    const button = document.getElementById("print");
    button.addEventListener("click", () => window.print());
    return button;
  }

  return { value, head, table, section, note, signOff, failed, printButton };
})();
