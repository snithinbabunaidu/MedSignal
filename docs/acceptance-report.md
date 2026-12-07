# Acceptance report

> **Draft.** Zenish's rows (5 to 9 and 12) are filled. Nithin's rows (1 to 4, 10, 11, 13, 14) say "to fill (Nithin)" and are not results yet. Each engineer checks the other's rows against the source files before this draft becomes the report.

Measured on 2026-12-07, commit `60376e1` (`main`), machine Apple M4 (10 cores, 16 GB, macOS, JDK 21.0.8), data FAERS 2014Q3 to 2026Q3.

## Summary

Of Zenish's six rows: 4 met, 0 not met, 2 not measured. Nithin's eight rows are still to fill, so the totals across all 14 are not known yet.

- **5 Label extraction:** not measured. The checked set (L6, human annotation) and the evaluator run (L7) are not done.
- **12 Interactions:** not measured. V5 depends on V4; neither has run.

## Results

| # | Criterion | Target | Measured | Result | How measured | Source |
|---|---|---|---|---|---|---|
| 1 | Data accounted | 100% of lines in the FAERS files are loaded or rejected with a reason | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | [I2](results/I2.md) |
| 2 | Drug identity | At least 95% of FAERS mentions of formulary drugs resolve to an `rxcui`; overall unmatched rate reported | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | [S2](results/S2.md) |
| 3 | Batch speed | Full rebuild under 45 minutes on an 8-core laptop; one new quarter under 5 minutes; daily label and recall run under 2 minutes | to fill (Nithin). Known so far: daily run 79 s, and 84 s with 459 new label versions (stopped at `quality.checks`); weekly run 130 s | to fill (Nithin) | to fill (Nithin) | C2 (no results file yet), [C3](results/C3.md) |
| 4 | Incremental correctness | Result tables after loading quarters one by one equal result tables after a full rebuild, row for row | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | C2 (no results file yet) |
| 5 | Label extraction | Precision at least 90% and recall at least 75% on a 50-label checked set; at least 90% of negated mentions handled correctly | No number: precision, recall and negation accuracy have not been computed (0 of 50 labels checked) | not measured | `labeltext.eval` against `data/reference/checked_labels/` (L7), once L6 has annotated the 50 labels | L7 (no results file yet), [L6](results/L6.md) |
| 6 | Traceability | 100% of signals link to counts and to a label passage or the list of sections searched | 100% (159,788 of 159,788 signals have a labeled status and counts a, b, c, d); 5,802 of 5,802 `labeled` or `negated_only` have a passage; 150,547 of 150,547 `unlabeled` list the sections searched; 3,439 `no_label` | met | Query on `results.Signal` after `labeltext.status`: count of signals by status, with null passage and empty section list per status | [L5](results/L5.md) |
| 7 | Change detection | A replayed day with a known new recall and a known label update produces exactly those change events | 2 of 2 events, 0 extra (`recall_opened` D-0100-2024, `label_updated` set-b 7 to 8) | met | `ChangeEventStageSpec`, test "yield exactly the known new recall and label update for a replayed day" (`C4/day1` then `C4/day2`) | [C4](results/C4.md) |
| 8 | App speed | 95% of page requests under 1 second | 100% (4,800 of 4,800 requests under 1,000 ms); p95 159 ms sequential, 625 ms with 8 concurrent | met | `ApiLatencySpec` (`LoadRunner`): every API call of the five pages, sequential then 8 concurrent | [A5](results/A5.md) |
| 9 | Tests | Every statistic and pipeline stage has a ScalaTest spec; CI green; at least 75% statement coverage in `pipeline` | 27 of 27 stages and 2 of 2 statistics files have a spec; CI green on `main` (903 + 79 + 1 tests, 0 failed); 89.70% statement coverage in `pipeline` | met | Stage list in `pipeline/src/main/resources/stages/` ticked against spec files; tests and coverage from CI run 47803161288 on `main` (`ddae746`), scoverage report | [F2](results/F2.md), [CI run](https://github.com/snithinbabunaidu/MedSignal/actions/runs/47803161288) |
| 10 | Early warning | At least 60% of about 20 known FDA warnings flagged before the FDA; median lead time at least 2 quarters | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | V2 (no results file yet) |
| 11 | Class effects | At least 3 known class-wide FDA warnings flagged before the FDA | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | V3 (no results file yet) |
| 12 | Interactions | Top 50 interaction pairs confirmed by the drug interactions section at least 3 times as often as random pairs | No number: 0 interaction pairs scored | not measured | V5 compares the top 50 pairs of V4 with random pairs against section 7 of their labels; V4 has not run | V5 (no results file yet) |
| 13 | Model ranking | PR-AUC at least 1.5 times that of the transparent score on the held-out years | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | V6 (no results file yet) |
| 14 | Optimization | At least one pipeline measured before and after, with what did not help | to fill (Nithin) | to fill (Nithin) | to fill (Nithin) | C6 (`docs/optimization-log.md` not written yet) |

## Notes per criterion

**3 Batch speed.** The machine is an Apple M4 laptop with 10 cores, not 8. The daily figures come from C3 and are partial: the run with new labels stopped at `quality.checks` (rejects of `labeltext.extract`, 1.98% of 1,720 rows against 1%), so publish did not run. The per-stage limit is open in `C5.conf`.

**6 Traceability.** The 3,439 `no_label` signals belong to drugs with no reference label. They link to their counts, and the drill-down says "No reference label was found for this drug, so the label could not be searched." instead of showing a passage or a section list. Both reviewers should agree that this meets "a label passage or the list of sections searched". If they don't, the row is `not met` at 156,349 of 159,788 (97.8%). The synonym file (L2) is not written yet, so the split between `labeled` and `unlabeled` will change when it is. The 100% will not.

**8 App speed.** Measured on a stand-in serving database (the result tables loaded directly), because publish (A1) is not merged. The pages and queries are the ones the officer uses. Re-run `ApiLatencySpec` once A1 publishes a real run.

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

## Hand-ins

| Hand-in | Where | Present |
|---|---|---|
| Working build | This repository; `docker compose up` (task A6) | No: `sbt` builds and runs; Docker Compose (A6) is not built |
| One-page architecture note | `docs/architecture-note.md` (task D1) | Yes (draft; the one-page print is not checked) |
| Optimization log | `docs/optimization-log.md` (task C6) | No |
| Demo | `docs/demo-script.md` (task D3) | Draft; not rehearsed |
