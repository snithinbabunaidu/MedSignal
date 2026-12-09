# Optimization log

One pipeline, FAERS raw text to `results.AdverseEventStat`, measured before and after three changes, one change at a time, with what did not help.

**Scope: the newest 8 of the 49 loaded quarters.** Every number in the two tables is from 2024Q4 to 2026Q3. The same commands run on all 49 quarters; that run was not made (it is many hours of timed runs). Where a full-data time exists from another task it is quoted beside the 8-quarter one and named as such.

## Setup

| | |
|---|---|
| Machine | Intel Core i7-13620H, 16 logical cores; 15 GB of memory given to WSL2; the WSL2 virtual disk |
| Software | Ubuntu 26.04 on WSL2, Temurin JDK 21, Spark 4.0.5, Delta Lake 4.0.1, Scala 2.13 |
| Spark | `local[*]`, driver heap 4 GB (`-Xmx4g`), one new JVM per run, nothing else running |
| Data | 8 quarters, 2024Q4 to 2026Q3: 2,865,631,117 bytes in the five table files, 3,269,380 DEMO rows, 41,077,801 rows in the six raw tables |
| Output | 1,495,237 rows of `results.AdverseEventStat` |
| Date | 2026-12-07 |

**The measured path.** Parse the FAERS files (I2), `clean.case` (S1), `clean.drug_xref` (S2), `clean.case_drug`, `clean.case_reaction`, `clean.case_outcome` (S3), `results.AdverseEventStat` (G1). Each table is written as its stage writes it and read back by the next step. Indications, the other three count tables, signals, labels and recalls are outside it, except in step 3, which runs whole stages.

**Runs.** Each variant ran three times, each time on a fresh copy of its data folder, and the median is reported. No run was discarded: the three times of every variant are within 6% of each other, and the text files had already been read by earlier runs.

**How each number was read.** Not from the screen of the Spark UI: a listener in the measuring program added up the task metrics the UI's Stages page shows, so that 35 runs could be recorded the same way.

- Wall time: around the work inside the JVM, without Spark's start-up (10 to 15 s more per command).
- Shuffle read and write: `shuffleReadMetrics.totalBytesRead` and `shuffleWriteMetrics.bytesWritten`, summed over every task of the run.
- Peak executor memory: the highest "peak execution memory" of any task of the run. The Executors page's peak JVM heap was not used: in local mode the executor is the driver, and its heap fills to the 4 GB limit in every run, so it tells the variants apart no better than the limit does.

**Same output.** After each run the output was compared with the reference, the third run of step 2: the same row count, and no row on either side that is not on the other. All 21 compared runs were equal (1,495,237 rows, 0 only here, 0 only in the reference). A faster run with a different output would not be an optimization.

## Results

| Step | Change | Wall time (s) | Shuffle read (MB) | Shuffle write (MB) | Peak executor memory (MB) | Change in wall time | Kept |
|---|---|---:|---:|---:|---:|---|---|
| 0 | Baseline: raw text, no pruning, no broadcast, full | 198.0 | 2,145 | 1,816 | 64 | n/a | n/a |
| 1 | Delta raw by quarter, column pruning | 59.9 | 1,701 | 1,700 | 64 | -69.7% | yes |
| 2 | Broadcast formulary and drug_xref | 58.6 | 965 | 965 | 335 | -2.2% | yes |
| 3 | Incremental quarter load (one quarter) | 150.8 | 2,935 | 2,935 | 1,691 | -39.6% against a full rebuild of 249.5 s | yes |

Two things the table does not show by itself:

- **Step 1 has a one-off cost.** Writing the raw Delta tables takes 172.0 s for these 8 quarters. The first build therefore costs 172.0 + 59.9 = 231.9 s, more than the baseline's 198.0 s. The gain comes with every rebuild after the first, and it is what makes step 3 possible: a new quarter adds one partition and the old ones are not parsed again.
- **Step 3 is compared with whole stages.** "Full rebuild" is the raw load and every FAERS stage up to the count tables, on 8 quarters: 249.5 s. The incremental run does the same stages' work for one new quarter. Against step 2's narrower path with its raw write (172.0 + 58.6 = 230.6 s) the change is -34.6%.

**On all 49 quarters** (from `docs/results/I2.md` and `docs/results/C2.md`, not measured again here): the raw load takes 24 min 56 s; the FAERS stages take 24 minutes for 47 quarters; one new quarter takes about 3.7 minutes. With 8 quarters a new quarter is an eighth of the data and the incremental run saves 40%; with 49 it is a fiftieth and saves about 85%.

## What did not help

| Candidate | Setting tried | Wall time (s) | Shuffle (MB) | Peak memory (MB) | Compared with | Why it did not help |
|---|---|---:|---:|---:|---|---|
| Shuffle partition count, adaptive execution on | 200 | 56.3 | 864 | 464 | Step 2: 128 partitions, merging of small partitions off, 58.6 s, 965 MB, 335 MB | 2.3 s faster here. With adaptive execution on, 200 and 64 differ by 1.8 s: it merges small partitions, as expected |
| | 64 | 54.5 | 860 | 464 | the same | 4.1 s faster here, with over a third more memory per task |
| | 16 | 50.6 | 626 | 519 | the same | The fastest on 8 quarters, 8.0 s or 14%. On all 49 quarters this setting ran out of memory in some runs and not in others (`docs/results/S3.md`), which is why the stages use 128 partitions without merging. The fastest setting on the sample is the one that fails at full size, so it was not adopted |
| Keeping the inputs of the count tables in memory | `persist` on cases, case drugs and case reactions before building the four count tables | 31.9 | 883 | 54 | The same four tables without `persist`: 29.6 s, 883 MB, 54 MB | 2.3 s slower (7.8%). Each table reads two or three columns of a Delta table, which is cheaper than filling a cache that the joins then compete with for memory |

Whether adaptive execution with 64 or more partitions is safe on all 49 quarters was not tested. It is the one finding here that might be worth a change to the stages' setting; it would be a separate pull request with a full-size run.

## Notes per step

The measuring program is not in the repository. It calls the public functions below; `raw` stands for the five raw datasets, read from the text files in step 0 and from the Delta tables after.

```scala
// the measured path, the same in steps 0, 1 and 2
Delta.overwrite(CaseDedup.build(raw.demo, raw.deleted), Tables.clean("case"))
val cases = Delta.read[Case](Tables.clean("case"))
DrugIdentity.ensureResolvedCandidates(DrugXrefStage.faersCandidates(raw.drug))
val xref = Delta.read[DrugXref](Tables.clean("drug_xref"))
Delta.overwrite(CaseDetailTransforms.caseDrug(raw.drug, cases, xref), Tables.clean("case_drug"))
Delta.overwrite(CaseDetailTransforms.caseReaction(raw.reac, cases, runId)._1, Tables.clean("case_reaction"))
Delta.overwrite(CaseDetailTransforms.caseOutcome(raw.outc, cases, runId)._1, Tables.clean("case_outcome"))
Delta.overwrite(
  EventCounts.eventStats(cases, caseDrug, caseReaction, caseOutcome, formulary),  // the four read back
  Tables.results("AdverseEventStat"))
```

Steps 0 to 2 run inside `LargeJoins` (128 shuffle partitions, no merging of small partitions), as the stages do.

**Step 0, baseline.** The raw rows come straight from the text files, parsed in the same job: for each quarter and file, `FaersFileLoader.load(...)(FaersLineParsers.demo).rows` and so on, joined with `union`; nothing raw is written. The loader keeps the parsed lines in Spark's cache, as it does in the real load, so each file is parsed once. Broadcast joins are off: `spark.sql.autoBroadcastJoinThreshold=-1` and `spark.sql.optimizer.disableHints=true` (the second switches off the `broadcast` hints in the code without changing it). In the plan the raw rows are read from the cache as whole rows, `InMemoryTableScan [row#3862]`, and every join is a `SortMergeJoin` (13 in the two plans recorded). Runs: 202.0, 198.0, 192.7 s.

**Step 1, Delta raw by quarter with column pruning.** `FaersRawStage.load(ctx, quarters)` writes the six raw tables once, partitioned by `quarter`: 172.0 s (174.6, 172.0, 170.2), 319 MB on disk against 2.87 GB of text. The path then reads `Delta.read[FaersDrug](Tables.raw("faers_drug"))` and the other four; broadcast joins still off. Pruning in the plan of `caseDrug`:

```
FileScan parquet [primaryid#44L,caseid#45L,role_cod#47,drugname#48,prod_ai#49,quarter#50]
ReadSchema: struct<primaryid:bigint,caseid:bigint,role_cod:string,drugname:string,prod_ai:string>
```

Five of the seven columns of the raw drug table are read (`drug_seq` is not; `quarter` is the partition column), and of `clean.case` only `ReadSchema: struct<primaryid:bigint>`, one column of ten. Runs: 59.9, 60.0, 59.7 s.

**Step 2, broadcast joins.** The default threshold and the hints are back; nothing else changes. Four of the six joins in the two recorded plans become broadcast joins, and two stay sort-merge joins (case drugs with case reactions, and with the case quarters, both on `caseid`):

```
BroadcastHashJoin [rawName#11153], [rawName#11136], Inner       drug_xref, 3.6 MB on disk
BroadcastHashJoin [rxcui#16045], [rxcui#16068], Inner           formulary, 152 rows
BroadcastHashJoin [primaryid#44L], [primaryid#5150L], LeftSemi  the versions kept in clean.case
BroadcastHashJoin [caseid#16044L], [caseid#16061L], LeftOuter   the outcome flags per case
```

With broadcast off the same four lines read `SortMergeJoin`. Both `drug_xref` and the formulary are small enough to broadcast. The shuffle falls by 43% (1,701 to 965 MB); the time by 1.3 s, because on 8 quarters the shuffle is not what the time goes on. The memory per task rises from 64 to 335 MB: a broadcast table is held in memory by every task that uses it. Runs: 59.0, 58.4, 58.6 s.

**Step 3, incremental quarter load.** A folder was built the full way from seven quarters (2024Q4 to 2026Q2) with the stages `raw.faers`, `clean.case`, `identity.drug_xref`, `clean.case_drug`, `clean.case_reaction`, `clean.case_outcome`, `clean.case_indication`, `signals.counts` and `incremental.faers` (which under `full` only records where it stands). Then 2026Q3 was added to `raw/faers` and two stages ran under the quarterly cadence: `incremental.faers`, then `signals.counts`. The stage reported `QuarterOutcome(2026Q3, 421404, 421401, 53609, 1596, 0, 0)`: 421,404 DEMO rows, 421,401 cases merged, 53,609 of them replacing an older version, 1,596 cases deleted. Runs: 154.2, 150.8, 148.7 s. The full rebuild it is compared with is the same nine stages on all eight quarters from the text files: 249.5, 251.9, 249.2 s.

The seven-quarter folder was given the reference `drug_xref` before its clean tables were built. A drug name is resolved once, when it first appears, so a quarter-by-quarter load can resolve a few names differently from a load in one go (`docs/results/C2.md`); with the same `drug_xref` the incremental output equals the reference row for row.

The incremental run has the largest shuffle and the most memory per task of all variants (2,935 MB, 1,691 MB): it merges into the clean tables and then rebuilds all four count tables from every case.

**Shuffle partitions.** Step 2's path with `spark.sql.shuffle.partitions` set to 200, 64 and 16 and adaptive execution left as Spark ships it, that is, outside `LargeJoins`. Runs: 55.1, 56.6, 56.3 s; 52.8, 54.7, 54.5 s; 50.6, 50.8, 49.6 s.

**Caching.** `EventCounts.eventStats`, `drugTotals`, `reactionTotals` and `quarterTotals` from the clean tables of the reference folder, each written to a scratch path, with and without `persist()` on the three inputs they share. Runs without: 29.6, 29.3, 31.0 s; with: 31.9, 32.2, 31.9 s.

## Not done, not verified

- **The 49-quarter run.** Everything measured here is on 8 quarters. The full-data times quoted come from I2 and C2, where each stage was started by itself.
- **The Spark UI itself** was not read; the listener reads the same task metrics.
- **Peak JVM heap** is not reported, for the reason given in Setup.
- **The other engineer has not yet repeated a row** from this log.
- The machine has 16 logical cores; criterion 3 names an 8-core laptop.
