# Acceptance report

> **Draft.** Zenish's rows (5 to 9 and 12) are filled. Nithin's rows (1 to 4, 10, 11, 13, 14) say "to fill (Nithin)" and are not results yet. Each engineer checks the other's rows against the source files before this draft becomes the report.

Measured from 2026-12-07 to 2026-12-09, from commit `60376e1` (`main`) and, for criterion 12, `feat/evaluation` at `3cc6d99`, machine Apple M4 (10 cores, 16 GB, macOS, JDK 21.0.8), data FAERS 2014Q3 to 2026Q3.

## Summary

Of Zenish's six rows: 4 met, 1 not met, 1 not measured. Nithin's eight rows are still to fill, so the totals across all 14 are not known yet.

- **5 Label extraction:** not measured. The checked set (L6, human annotation) and the evaluator run (L7) are not done.
- **12 Interactions:** not met. 0 of the top 50 interaction pairs are confirmed by a label, against 31 of 989 random formulary pairs (3.1%), so the ratio is 0 against a target of 3. The top pairs of V4's ranking are report clusters, not interactions.

## Results

| # | Criterion | Target | Measured | Result | How measured | Source |
|---|---|---|---|---|---|---|
| 1 | Data accounted | 100% of lines in the FAERS files are loaded or rejected with a reason | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | [I2](results/I2.md) |
| 2 | Drug identity | At least 95% of FAERS mentions of formulary drugs resolve to an `rxcui`; overall unmatched rate reported | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | [S2](results/S2.md) |
| 3 | Batch speed | Full rebuild under 45 minutes on an 8-core laptop; one new quarter under 5 minutes; daily label and recall run under 2 minutes | to fill (Nithin) for full rebuild and one quarter. Daily (C3, 2026-12-09): 94 s with 396 new label versions, stopped at `quality.checks` before publish; 108 s for a run that published; weekly run 130 s | to fill (Nithin) | to fill (Nithin) | [C2](results/C2.md), [C3](results/C3.md) |
| 4 | Incremental correctness | Result tables after loading quarters one by one equal result tables after a full rebuild, row for row | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | C2 (no results file yet) |
| 5 | Label extraction | Precision at least 90% and recall at least 75% on a 50-label checked set; at least 90% of negated mentions handled correctly | No number: precision, recall and negation accuracy have not been computed (0 of 50 labels checked) | not measured | `labeltext.eval` against `data/reference/checked_labels/` (L7), once L6 has annotated the 50 labels | L7 (no results file yet), [L6](results/L6.md) |
| 6 | Traceability | 100% of signals link to counts and to a label passage or the list of sections searched | 100% (159,788 of 159,788 signals have a labeled status and counts a, b, c, d); 5,802 of 5,802 `labeled` or `negated_only` have a passage; 150,547 of 150,547 `unlabeled` list the sections searched; 3,439 `no_label` | met | Query on `results.Signal` after `labeltext.status`: count of signals by status, with null passage and empty section list per status | [L5](results/L5.md) |
| 7 | Change detection | A replayed day with a known new recall and a known label update produces exactly those change events | 2 of 2 events, 0 extra (`recall_opened` D-0100-2024, `label_updated` set-b 7 to 8) | met | `ChangeEventStageSpec`, test "yield exactly the known new recall and label update for a replayed day" (`C4/day1` then `C4/day2`) | [C4](results/C4.md) |
| 8 | App speed | 95% of page requests under 1 second | 100% (4,800 of 4,800 requests under 1,000 ms, 0 errors) on the real published database; p95 70 ms sequential, 57 ms with 8 concurrent | met | `ApiLatencySpec` (`LoadRunner`): every API call of the five pages, 200 each sequential then 8 concurrent, against `sbt app/run` | [A5](results/A5.md) |
| 9 | Tests | Every statistic and pipeline stage has a ScalaTest spec; CI green; at least 75% statement coverage in `pipeline` | 27 of 27 stages and 2 of 2 statistics files have a spec; CI green on `main` (903 + 79 + 1 tests, 0 failed); 89.70% statement coverage in `pipeline` | met | Stage list in `pipeline/src/main/resources/stages/` ticked against spec files; tests and coverage from CI run 47803161288 on `main` (`ddae746`), scoverage report | [F2](results/F2.md), [CI run](https://github.com/snithinbabunaidu/MedSignal/actions/runs/47803161288) |
| 10 | Early warning | At least 60% of about 20 known FDA warnings flagged before the FDA; median lead time at least 2 quarters | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | V2 (no results file yet) |
| 11 | Class effects | At least 3 known class-wide FDA warnings flagged before the FDA | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | V3 (no results file yet) |
| 12 | Interactions | Top 50 interaction pairs confirmed by the drug interactions section at least 3 times as often as random pairs | Ratio 0.00: top 50 pairs 0% (0 of 50 checkable, 95% CI 0.0% to 7.1%); random formulary pairs 3.1% (31 of 989 checkable, 95% CI 2.2% to 4.4%) | not met | Stage `advanced.interactioncheck`: ingredient name of each drug searched whole-word in the other drug's drug interactions section (LOINC 34073-7) of its current reference label | [V5](https://github.com/snithinbabunaidu/MedSignal/blob/feat/evaluation/docs/results/V5.md) |
| 13 | Model ranking | PR-AUC at least 1.5 times that of the transparent score on the held-out years | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | V6 (no results file yet) |
| 14 | Optimization | At least one pipeline measured before and after, with what did not help | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | C6 (`docs/optimization-log.md` not written yet) |

## Notes per criterion

**3 Batch speed.** The machine is an Apple M4 laptop with 10 cores, not 8. The daily part is under 2 minutes both ways it was measured, but no single run with new labels has published yet. With the per-stage reject limit in, the run with 396 new label versions (94 s) stopped at `quality.checks` on `row_count results.ChangeEvent` (93 rows, 82.35% more than 51, allowed 50%). That table only grows, so the 50% rule is the wrong check for it while it is small; the fix is in `C5.conf` (Nithin). The 108 s run published, but it passed only because the failed run had already raised the baseline.

**6 Traceability.** The 3,439 `no_label` signals belong to drugs with no reference label. They link to their counts, and the drill-down says "No reference label was found for this drug, so the label could not be searched." instead of showing a passage or a section list. Both reviewers should agree that this meets "a label passage or the list of sections searched". If they don't, the row is `not met` at 156,349 of 159,788 (97.8%). The synonym file (L2) is not written yet, so the split between `labeled` and `unlabeled` will change when it is. The 100% will not.

**8 App speed.** Measured again on 2026-12-09 on the real serving database filled by publish (A1): 2,901,416 rows, 159,788 signals. The first measurement, on a stand-in database before A1, gave 159 ms and 625 ms. The A5 re-run is on `feat/runs-and-app` until it merges.

**9 Tests.** The latest commit on `main` (`60376e1`, the merge of PR #14) was still running in CI when this was written. The numbers are from the run before it on `main` (`ddae746`). Replace them with the run on the final commit. The statistics files are `Disproportionality` and `TwoByTwo`, covered by `DisproportionalitySpec` and `DisproportionalityPropertySpec`. The `labels` module has 87.09% statement coverage; the criterion is about `pipeline` only.

| Stage | Spec |
|---|---|
| `changes.events` | `ChangeEventStageSpec` |
| `clean.case` | `CaseStageSpec` |
| `clean.case_drug`, `clean.case_indication`, `clean.case_outcome`, `clean.case_reaction` | `CaseDetailStagesSpec` |
| `clean.label_version` | `LabelVersionsSpec` |
| `clean.recall` | `RecallTransformsSpec` |
| `identity.drug_xref` | `DrugIdentitySpec` |
| `incremental.recalls` | `RecallIncrementalStageSpec` |
| `labeltext.eval` | `ExtractionScoreStageSpec` |
| `labeltext.extract` | `LabeledReactionStageSpec` |
| `labeltext.status` | `LabeledStatusSpec` |
| `quality.checks` | `QualityStageSpec` |
| `raw.faers` | `FaersRawStageSpec` |
| `raw.fda_warning` | `FdaWarningStageSpec` |
| `raw.formulary` | `FormularyStageSpec` |
| `raw.labels` | `LabelRawStageSpec` |
| `raw.partd` | `PartDRawStageSpec` |
| `raw.recalls` | `RecallRawStageSpec` |
| `raw.rxnorm` | `RxNormRawStageSpec` |
| `raw.trials` | `TrialsRawStageSpec` |
| `results.drug` | `DrugResultsSpec` |
| `results.label` | `LabelResultsSpec` |
| `results.recall` | `RecallResultsSpec` |
| `signals.counts` | `EventCountsStageSpec` |
| `signals.signal` | `SignalBuilderSpec` |

**12 Interactions.** Measured with V5's stage on `results.InteractionSignal` rebuilt on this machine with V4's code (the same 1,468,992 rows and 237,247 candidates as V4's results). The hand review in V5 finds the top 50 are report clusters (for example insulin glargine with adalimumab), which no label would name; the confirmed random pairs are mostly real interactions (levothyroxine with amiodarone, lansoprazole with methotrexate). So the label check works, and V4's ranking is what misses the target. Against random pairs reported together in FAERS the rate is 5.1% (50 of 990), and the ratio is also 0. V5 is on `feat/evaluation` (pull request #19), not yet on `main`; the link points at that branch until it merges.

## Hand-ins

| Hand-in | Where | Present |
|---|---|---|
| Working build | This repository; `docker compose up` (task A6) | No: `sbt` builds and runs; Docker Compose (A6) is not built |
| One-page architecture note | `docs/architecture-note.md` (task D1) | Yes (draft; the one-page print is not checked) |
| Optimization log | `docs/optimization-log.md` (task C6) | No |
| Demo | `docs/demo-script.md` (task D3) | Draft; not rehearsed |
