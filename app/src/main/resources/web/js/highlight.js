// Locates the matched term in a label passage. Offsets are tried first; L5 stores the sentence's offsets in
// the section text, so they usually do not fit the passage and the text search is used.
"use strict";

function highlightRange(passage, start, end, term) {
  const text = String(passage ?? "");
  const wanted = String(term ?? "").toLowerCase();
  if (Number.isInteger(start) && Number.isInteger(end) && start >= 0 && start < end && end <= text.length &&
      text.slice(start, end).toLowerCase() === wanted) {
    return { before: text.slice(0, start), match: text.slice(start, end), after: text.slice(end) };
  }
  const at = wanted ? text.toLowerCase().indexOf(wanted) : -1;
  if (at >= 0) {
    return { before: text.slice(0, at), match: text.slice(at, at + wanted.length), after: text.slice(at + wanted.length) };
  }
  return { before: text, match: "", after: "" };
}

/** The passage as text nodes, the match inside <mark>. */
function highlightedPassage(passage, start, end, term) {
  const parts = highlightRange(passage, start, end, term);
  const block = document.createElement("blockquote");
  block.className = "passage";
  block.append(document.createTextNode(parts.before));
  if (parts.match) {
    const mark = document.createElement("mark");
    mark.textContent = parts.match;
    block.append(mark);
  }
  block.append(document.createTextNode(parts.after));
  return block;
}
