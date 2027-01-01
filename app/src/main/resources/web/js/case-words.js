"use strict";
// how the steps and assessments of a recall case read, for the case page and the list
const CaseWords = (() => {
  const STEPS = { assess: "Assessed", pull: "Pulled", notify: "Notified", return: "Returned", replace: "Replaced", close: "Closed" };
  const ACTIONS = { assess: "Assess", pull: "Pull from shelves", notify: "Notify staff", return: "Return to supplier", replace: "Replace", close: "Close the case" };
  const ASSESSMENTS = { affects_us: "Affects us", not_us: "Not us", cannot_tell: "Cannot tell" };
  const TONES = { affects_us: "class-i", cannot_tell: "class-ii", not_us: "class-iii" };
  const link = number => `case.html?${new URLSearchParams({ recall: number })}`;
  const badge = (assessment, closed) => MedSignal.badge(`${closed ? "Closed: " : ""}${ASSESSMENTS[assessment] ?? assessment}`, TONES[assessment]);
  return { STEPS, ACTIONS, ASSESSMENTS, link, badge };
})();
