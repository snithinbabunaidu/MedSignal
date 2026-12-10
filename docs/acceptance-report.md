# Acceptance report

> **Draft.** All 14 rows are filled: Zenish's are 5 to 9 and 12, Nithin's are 1 to 4, 10, 11, 13 and 14. Each engineer checks the other's rows against the source files before this draft becomes the report.

Measured from 2026-12-03 to 2026-12-10, data FAERS 2014Q3 to 2026Q3, on two machines:

- **Zenish's rows:** commit `60376e1` (`main`), for criterion 12 `feat/evaluation` at `3cc6d99` (now on `main`), for criterion 9 the CI run on `94c3485`, and for criterion 6 a check of the published database on 2026-12-10; Apple M4 (10 cores, 16 GB, macOS, JDK 21.0.8).
- **Nithin's rows:** the results notes on `main` at `4a77904`; Intel Core i7-13620H (16 logical cores), Ubuntu 26.04 on WSL2 with 15 GB, Temurin JDK 21, Spark 4.0.5, `local[*]`, 4 GB heap. This machine has no label tables.

## Summary

Of the 14 criteria: 8 met, 1 not met, 5 not measured.

- **3 Batch speed:** not measured. No full rebuild has been timed end to end: the nine FAERS stages take 24.0 minutes for 47 quarters, each started by itself, and the orchestrated `run full` was not run. The other two parts are under their targets: about 3.7 minutes for one new quarter (derived from a two-quarter run) and 94 s and 108 s for the daily run.
- **5 Label extraction:** not measured. The checked set (L6, human annotation) and the evaluator run (L7) are not done.
- **10 Early warning:** not measured. The backtest ran on a machine with no label tables, so no signal could be called unlabeled: 0 of 22 warnings by the rule. By the counts alone 18 of 22 were a candidate before the FDA's warning, which is a loose upper bound and not the criterion.
- **11 Class effects:** not measured, for the same reason: 0 of 8 class-wide warnings by the rule, 6 of 8 by the counts alone.
- **12 Interactions:** not met. None of the top 50 pairs of V4's ranking is named in either drug's label (0 of 50), against 31 of 989 random formulary pairs (3.1%), so the ratio is 0 against a target of 3. The top pairs are report clusters, not interactions.
- **13 Model ranking:** not measured. The ranking model (V6) has not been run.

## Results

| # | Criterion | Target | Measured | Result | How measured | Source |
|---|---|---|---|---|---|---|
| 1 | Data accounted | 100% of lines in the FAERS files are loaded or rejected with a reason | 100% (232,047,592 of 232,047,592 data lines in 277 files: 232,047,588 loaded, 4 rejected with the reason `missing role_cod`) | met | Stage `raw.faers` checks lines = rows + rejects for each file before it writes; `FaersAccounting.audit` then counted the lines of every file again against the stored tables and rejects, and `wc -l` on the 245 table files gives the same totals | [I2](results/I2.md) |
| 2 | Drug identity | At least 95% of FAERS mentions of formulary drugs resolve to an `rxcui`; overall unmatched rate reported | 99.61% (32,310,798 of 32,435,884 mentions of formulary drugs resolve); overall unmatched rate 5.69% (4,622,797 of 81,180,606 drug rows) | met | `IdentityReport` on `raw.faers_drug` and `clean.drug_xref`: a drug row is a formulary mention when its name or its active-ingredient text contains a formulary ingredient name as whole words | [S2](results/S2.md) |
| 3 | Batch speed | Full rebuild under 45 minutes on an 8-core laptop; one new quarter under 5 minutes; daily label and recall run under 2 minutes | Full rebuild: no end-to-end time; the nine FAERS stages took 1,438 s (24.0 minutes) for 47 quarters, each started by itself on 16 logical cores, and the orchestrated `run full` with labels, recalls and RxNorm was not run. One new quarter: about 3.7 minutes, derived from a two-quarter run of 354 s; a run with exactly one new quarter was not timed on the full data. Daily (C3, 2026-12-09): 94 s with 396 new label versions, stopped at `quality.checks` before publish; 108 s for a run that published; weekly run 130 s | not measured | Each FAERS stage through `StageRunner <stage> --cadence full`, wall time of the whole command; `incremental.faers` on the quarterly cadence for 2026Q2 and 2026Q3 in one run; `medsignal.run.Main run daily` and `run weekly` | [C2](results/C2.md), [C3](results/C3.md) |
| 4 | Incremental correctness | Result tables after loading quarters one by one equal result tables after a full rebuild, row for row | 7 of 7 clean and result tables equal, 0 rows on one side only (`results.Signal` 159,785 rows, `results.AdverseEventStat` 5,363,255 rows): 47 quarters loaded the full way and 2026Q2 and 2026Q3 loaded incrementally, against a full rebuild of all 49 with the same `clean.drug_xref`. Against a rebuild that resolves every drug name in one go, 5,391 of 159,788 `Signal` rows and 210 of 5,363,281 `AdverseEventStat` rows have no equal row | met | `CompareDataDirs`, a two-way row comparison of two data folders; `IncrementalEqualsFullSpec` does the same on three fixture quarters loaded one by one | [C2](results/C2.md) |
| 5 | Label extraction | Precision at least 90% and recall at least 75% on a 50-label checked set; at least 90% of negated mentions handled correctly | No number: precision, recall and negation accuracy have not been computed (0 of 50 labels checked) | not measured | `labeltext.eval` against `data/reference/checked_labels/` (L7), once L6 has annotated the 50 labels | L7 (no results file yet), [L6](results/L6.md) |
| 6 | Traceability | 100% of signals link to counts and to a label passage or the list of sections searched | 100% (159,788 of 159,788 signals have a labeled status and counts a, b, c, d); 5,802 of 5,802 `labeled` or `negated_only` have a passage; 150,547 of 150,547 `unlabeled` list the sections searched; 3,439 `no_label` | met | Query on `results.Signal` after `labeltext.status`: count of signals by status, with null passage and empty section list per status | [L5](results/L5.md) |
| 7 | Change detection | A replayed day with a known new recall and a known label update produces exactly those change events | 2 of 2 events, 0 extra (`recall_opened` D-0100-2024, `label_updated` set-b 7 to 8) | met | `ChangeEventStageSpec`, test "yield exactly the known new recall and label update for a replayed day" (`C4/day1` then `C4/day2`) | [C4](results/C4.md) |
| 8 | App speed | 95% of page requests under 1 second | 100% (4,800 of 4,800 requests under 1,000 ms, 0 errors) on the real published database; p95 70 ms sequential, 57 ms with 8 concurrent | met | `ApiLatencySpec` (`LoadRunner`): every API call of the five pages, 200 each sequential then 8 concurrent, against `sbt app/run` | [A5](results/A5.md) |
| 9 | Tests | Every statistic and pipeline stage has a ScalaTest spec; CI green; at least 75% statement coverage in `pipeline` | 38 of 38 stages and 2 of 2 statistics files have a spec; CI green on `main` (`pipeline` 1,209, `labels` 94, `app` 49 tests, 0 failed, 1 canceled); 86.77% statement coverage in `pipeline` | met | Stage list in `pipeline/src/main/resources/stages/` ticked against spec files; tests and coverage from CI run 48675877010 on `main` (`94c3485`), scoverage report | [F2](results/F2.md), [CI run](https://github.com/snithinbabunaidu/MedSignal/actions/runs/48675877010) |
| 10 | Early warning | At least 60% of about 20 known FDA warnings flagged before the FDA; median lead time at least 2 quarters | 0 of 22 warnings (0.0%) flagged before the FDA by the rule, and no median lead: the backtest ran without label tables, so no signal could be called unlabeled. By the counts alone, an upper bound: 18 of 22 (81.8%) were a candidate at least one quarter before the warning, median lead 14 quarters over the 20 warnings with a matched pair | not measured | Stages `backtest.asof` (signals as of each of the 49 quarters) and `backtest.scoring` against the 22 warnings of `raw.fda_warning`, with `medsignal.evaluation.enabled=true` | [V2](results/V2.md), [V1](results/V1.md) |
| 11 | Class effects | At least 3 known class-wide FDA warnings flagged before the FDA | 0 of 8 class-wide warnings flagged before the FDA by the rule (at least 2 drugs of a class with an unlabeled signal): without label tables nothing is unlabeled. By the counts alone, an upper bound: 6 of 8 | not measured | Stage `advanced.classeffect` on `results.SignalHistory` and the 8 class-scope warnings of `raw.fda_warning`; the counts-only figure with `medsignal.classeffect.countNoLabel=true` | [V3](results/V3.md) |
| 12 | Interactions | Top 50 interaction pairs confirmed by the drug interactions section at least 3 times as often as random pairs | Ratio 0.00: top 50 pairs 0% (0 of 50 checkable, 95% CI 0.0% to 7.1%); random formulary pairs 3.1% (31 of 989 checkable, 95% CI 2.2% to 4.4%) | not met | Stage `advanced.interactioncheck`: ingredient name of each drug searched whole-word in the other drug's drug interactions section (LOINC 34073-7) of its current reference label | [V5](results/V5.md) |
| 13 | Model ranking | PR-AUC at least 1.5 times that of the transparent score on the held-out years | Pending, no number: the ranking model (V6) has not been run, so there is no PR-AUC for the model or for the transparent score (0 of 2 values) | not measured | To come from V6: PR-AUC of the model and of the transparent score on the held-out years, and their ratio | V6 (no results file yet) |
| 14 | Optimization | At least one pipeline measured before and after, with what did not help | 1 pipeline (FAERS text to `results.AdverseEventStat`) measured before and after 3 changes, on the newest 8 of the 49 quarters, median of 3 runs: 198.0 s to 59.9 s with raw as Delta by quarter and column pruning (one-off write 172.0 s); 59.9 s to 58.6 s with broadcast joins (shuffle 1,701 to 965 MB); one new quarter 150.8 s against a full rebuild of 249.5 s. Did not help: keeping the inputs in memory (29.6 s without, 31.9 s with); 16 shuffle partitions with adaptive execution (50.6 s against 58.6 s on 8 quarters, but the setting that runs out of memory on all 49) | met | A measuring program calls the stages' public functions, one new JVM per run; a listener adds up the task metrics; the output of every variant was compared with the reference (1,495,237 rows, 0 rows on one side only, in all 21 compared runs) | [C6](results/C6.md), [optimization log](optimization-log.md) |

## Notes per criterion

**1 Data accounted.** A data line is every line but the header and, in a deleted-case list, every line that is not blank. 19 of the 32 deleted-case lists begin with a line that holds a single space; it is skipped and counted (19 lines), neither loaded nor rejected. The four rejects are DRUG lines with a drug name and no role code. No line in any file has a wrong number of fields.

**2 Drug identity.** A row that names a formulary drug only by a brand that did not resolve is not counted as a mention, so it is outside the 99.61%; the overall rate (94.31% of all drug rows resolve) is the check on those. "Resolved" means the name has an `rxcui`, not that it is the formulary one. Before the 23 override rows and five hydrate words the rate was 99.10% (32,145,493 of 32,435,884). The brand notes in the override file have not been checked against a second source.

**3 Batch speed, full rebuild and one quarter.** These two parts were measured on the Intel machine with 16 logical cores, not 8. The row is `not measured` because no orchestrated `run full` has been timed on either machine. What exists is the nine FAERS stages (`raw.faers` to `signals.signal`), each its own command with about 20 s of start-up in each figure: 1,438 s for 47 quarters, of which `raw.faers` 985 s. In I2's run `raw.faers` took 1,486 s for all 49 quarters while other commands shared the machine. RxNorm, labels, recalls, trials, the checks and publish are not in that total. The one-quarter figure is read from the log of a run that loaded 2026Q2 and 2026Q3 together (354 s): 21 s to parse the quarter, 92 s to merge and refresh the clean tables, 86 s to rebuild the result tables, about 25 s of start-up. C6 timed one new quarter by itself at 150.8 s, but on a folder of 8 quarters.

**3 Batch speed, daily.** The machine is an Apple M4 laptop with 10 cores, not 8. The daily part is under 2 minutes both ways it was measured, but no single run with new labels has published yet. With the per-stage reject limit in, the run with 396 new label versions (94 s) stopped at `quality.checks` on `row_count results.ChangeEvent` (93 rows, 82.35% more than 51, allowed 50%). That table only grows, so the 50% rule is the wrong check for it while it is small; the fix is in `C5.conf` (Nithin). The 108 s run published, but it passed only because the failed run had already raised the baseline.

**4 Incremental correctness.** The row is `met` on this reading: the incremental load and a full rebuild give the same tables when both use the same drug identity table. A drug name is resolved once, when it first appears, so a quarter-by-quarter load and a rebuild from nothing can resolve a few names differently: `clean.drug_xref` differs in 37 and 32 of about 608,700 rows between the two folders, a few hundred drug rows follow, and every signal that shares a total with an affected pair then differs in its `b`, `c` or `d` (the two `Signal` tables differ by three rows in size). Both reviewers should agree on the reading. If "a full rebuild" means a rebuild from nothing, the row is `not met` at 5,391 of 159,788 `Signal` rows (3.4%). On the real data only the last two quarters were loaded incrementally; the test loads three fixture quarters one by one. See also [data issues](data-issues.md), row 27.

**6 Traceability.** The 3,439 `no_label` signals belong to drugs with no reference label. They link to their counts, and the drill-down says "No reference label was found for this drug, so the label could not be searched." instead of showing a passage or a section list. Both reviewers should agree that this meets "a label passage or the list of sections searched". If they don't, the row is `not met` at 156,349 of 159,788 (97.8%). The synonym file (L2) is not written yet, so the split between `labeled` and `unlabeled` will change when it is. The 100% will not.

Checked again on 2026-12-10 on the published serving database (run `20261209-201900-0a5d45`): 159,788 signals, all with counts a, b, c and d. 5,786 `labeled` and 26 `negated_only`, all with a passage; 150,537 `unlabeled`, all with a section list; 3,439 `no_label`. The split moved by 10 signals from `unlabeled` to `labeled` since L5 (new label versions from the daily run); the 100% holds.

**8 App speed.** Measured again on 2026-12-09 on the real serving database filled by publish (A1): 2,901,416 rows, 159,788 signals. The first measurement, on a stand-in database before A1, gave 159 ms and 625 ms. The re-run is in [A5](results/A5.md).

**9 Tests.** From the CI run on `94c3485` (2026-12-10), the newest commit on `main`, merged into this branch. Take the run on the final commit again if `main` moves before the pull request. The canceled test is `ApiLatencySpec`, which runs only against a running app (criterion 8). The statistics files are `Disproportionality` and `TwoByTwo`, covered by `DisproportionalitySpec` and `DisproportionalityPropertySpec`. Statement coverage of the other modules: `app` 88.34%, `labels` 88.36%; the criterion is about `pipeline` only. One spec covers a stage's logic but not the stage class: `advanced.trial_evidence` is tested through `TrialEvidenceBuilderSpec` and `TrialEvidencePublisherSpec`.

| Stage | Spec |
|---|---|
| `advanced.classeffect` | `ClassEffectStageSpec` |
| `advanced.exposure` | `ExposureStageSpec` |
| `advanced.interactioncheck` | `InteractionCheckStageSpec` |
| `advanced.interactions` | `InteractionStageSpec`, `InteractionGraphSpec` |
| `advanced.trial_evidence` | `TrialEvidenceBuilderSpec` |
| `backtest.asof` | `AsOfSignalsSpec` |
| `backtest.scoring` | `BacktestScoringSpec` |
| `changes.events` | `ChangeEventStageSpec` |
| `clean.case` | `CaseStageSpec` |
| `clean.case_drug`, `clean.case_indication`, `clean.case_outcome`, `clean.case_reaction` | `CaseDetailStagesSpec` |
| `clean.label_version` | `LabelVersionsSpec` |
| `clean.recall` | `RecallTransformsSpec` |
| `identity.drug_xref` | `DrugIdentitySpec` |
| `incremental.faers` | `FaersIncrementalStageSpec`, `IncrementalEqualsFullSpec` |
| `incremental.recalls` | `RecallIncrementalStageSpec` |
| `labeltext.eval` | `ExtractionScoreStageSpec` |
| `labeltext.extract` | `LabeledReactionStageSpec` |
| `labeltext.status` | `LabeledStatusSpec` |
| `publish.serving` | `PublishStageSpec` |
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
| `triage.merge` | `TriageMergeStageSpec` |
| `triage.status` | `TriageStatusStageSpec` |

**10 Early warning.** A warning counts as flagged when a matching drug and reaction is a candidate and is unlabeled at the time. Nithin's machine has no label tables, so every row of the history is `no_label`; the zeros say that the label comparison did not run, not that the method fails. `medianLeadEverFlagged` is empty for the same reason. The counts-only figure is a loose upper bound for two reasons: for 13 of the 20 matched warnings the first candidate quarter is 2014Q3, the first quarter loaded, and a reaction that was a candidate may already have been on the label ([I8](results/I8.md) lists the warnings that strengthened existing wording). Two warnings never pass the screen in any quarter (naproxen with oligohydramnios, lamotrigine with arrhythmia). 22 warnings is a small sample: one warning is 4.5 points of the share. To measure the criterion, `backtest.asof` and `backtest.scoring` have to run where the label tables are; the two take about 16 minutes together without labels.

**11 Class effects.** Same cause and same remedy as criterion 10: rebuild the history where the labels are, then run `advanced.classeffect` with its default settings. Of the six warnings flagged by the counts alone, the rule already holds in 2014Q3 for two and in 2014Q4 for two more, so their lead is mostly the distance from the start of the data. The two not flagged are DPP-4 inhibitors with arthralgia (the pooled table never passes the screen) and fluoroquinolones with hypoglycaemia (first held in the quarter of the warning).

**12 Interactions.** Measured with V5's stage on `results.InteractionSignal` rebuilt on this machine with V4's code (the same 1,468,992 rows and 237,247 candidates as V4's results). The hand review in V5 finds the top 50 are report clusters (for example insulin glargine with adalimumab), which no label would name; the confirmed random pairs are mostly real interactions (levothyroxine with amiodarone, lansoprazole with methotrexate). So the label check works, and V4's ranking is what misses the target. Against random pairs reported together in FAERS the rate is 5.1% (50 of 990), and the ratio is also 0. V5 is on `feat/evaluation` (pull request #19), not yet on `main`; the link points at that branch until it merges.

**14 Optimization.** Everything was measured on the newest 8 of the 49 loaded quarters (2024Q4 to 2026Q3); the same commands were not run on all 49. The first change has a one-off cost: the first build takes 172.0 + 59.9 = 231.9 s, more than the baseline's 198.0 s, and the gain comes with every rebuild after it. The numbers were recorded by a listener that reads the task metrics the Spark UI shows, not read from the UI's pages. The other engineer has not yet repeated a row of the log.

## Hand-ins

| Hand-in | Where | Present |
|---|---|---|
| Working build | This repository; `docker compose up` (task A6) | Yes: `sbt` builds and runs, and `docker compose up` starts the database, the pipeline run and the app on a data folder that already holds the result tables ([A6](results/A6.md)). There is no sample data set, and it has not been run on a second machine |
| One-page architecture note | `docs/architecture-note.md` (task D1) | Yes (draft; the one-page print is not checked) |
| Optimization log | `docs/optimization-log.md` (task C6) | Yes (measured on 8 of the 49 quarters) |
| Demo | `docs/demo-script.md` (task D3) | Draft; Zenish's blocks checked against the published database; not rehearsed (rehearsal with both engineers on the Docker Compose stack) |
