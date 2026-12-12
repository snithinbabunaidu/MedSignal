# Web redesign and Insights page

Checked on 2026-12-11 in a Chromium browser at 1280 × 900 and 390 × 844, against `sbt app/run` on port 8090.

## What changed

**Look.** One stylesheet, `web/css/app.css`, with variables for colour, type, space, shape and motion.

- Palette: plum `#372F36`, linen `#F2ECE5`, rust `#9F553C` (the one accent), maple `#B29762`, cement `#8D8C7D`, avocado `#C0C26B`.
- Chart series: rust `#9F553C`, olive `#948A1C`, violet `#5F5A9E`, checked for colour-vision deficiency and 3:1 contrast.
- Type: Poppins 400 to 700, bundled in `web/fonts/` (SIL Open Font License, `fonts/LICENSE.txt`). Columns of figures use a system face, because Poppins has no equal-width digits.
- Shape: rounded corners on cards and controls, pill-shaped status tags.
- Motion: cross-fade between pages, staggered entry, bars and lines that grow in. All of it is off when the reader asks for reduced motion.
- Icon: `web/icons/medsignal.png`, the browser tab icon and the header logo.
- Every status is written as text as well as coloured. Empty tables and panels say why they are empty.

The page file names and the existing API calls are unchanged.

**Insights page.** `insights.html`, linked from the header and from Today. It is a page of its own so that Today stays a short morning check; Today carries six of the headline figures. It shows headline tiles, signals by first-flagged quarter, label status, signals by class, the drugs with the most signals, the strongest and fastest growing signals, cases by quarter, the share of serious reports, the most widely signalled reactions, triage progress, flags, open recalls by class, exposure and trial coverage, and a pipeline line. Charts are hand-written SVG and HTML, most with a table view. No library and no external request.

## New endpoints

All read-only, under `/api/insights/`, answering 503 before the first publish.

| Endpoint | Gives |
|---|---|
| `GET overview` | counts of drugs, classes, signals, reactions and flags; label status and triage breakdowns; open recalls by class; exposure and trial coverage; last publish time |
| `GET classes` | drugs, signals, not on the label, open and spike-flagged per drug class |
| `GET drugs?limit=` | the drugs with the most signals |
| `GET reactions?limit=` | the reactions that are a signal for the most drugs |
| `GET first-flagged` | signals by the quarter first flagged |
| `GET quarters` | cases, serious cases and deaths behind the signals, by quarter |
| `GET growing?limit=&minCases=` | the signals that grew most over four quarters (default at least 50 cases) |
| `GET seriousness` | signals in ten bands of the share of serious reports |

Times on the full serving database (159,788 signals), one `curl` request each: `overview` 1.2 s, `quarters` 2.7 s, the others under 0.7 s. The page loads `quarters` last so that it holds nothing else up.

## Checks

- `sbt app/test`: 69 tests passed, 1 cancelled (`ApiLatencySpec`, which needs `MEDSIGNAL_PERF_URL`). 20 of them are new.
- `sbt scalafmtCheckAll scalafmtSbtCheck`: clean.
- `selftest.html`: 6 of 6 passed.
- Filters, a drug page, sorting by reporting rate and an Escalate were clicked through. The triage click was made on a throwaway database built from the test seed, because a decision cannot be removed once written.

## Not verified

- **Full data.** This machine's database has no labels, recalls, change events, check results, exposure or trial evidence. Those views were checked only on the five-signal test seed, not on a database with the full label and recall tables.
- PostgreSQL. The new queries were run on H2 only.
- Browsers other than Chromium, a screen reader, and the page transitions on a machine other than this one.
- The other modules' tests; they are left to the `build` check.
