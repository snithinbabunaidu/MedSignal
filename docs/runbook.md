# Runbook

How to run MedSignal and what to do when a run goes wrong. Setup is in [setup.md](setup.md), design in [architecture.md](architecture.md).

Every command runs from the repository root. Run Spark code through sbt only: sbt passes the JVM options Spark needs on JDK 21.

## 1. Before you start

- **Prerequisites:** JDK 21, an sbt 1.x launcher and Git, on Linux, macOS, or Windows through WSL2 ([setup.md](setup.md#1-prerequisites)). `sbt test` passes.
- **Data:** everything is under `data/`, set by `medsignal.dataDir` (environment variable `MEDSIGNAL_DATA_DIR`). Only `data/reference/` is in Git: the formulary, the FDA warning list and the checked labels. The rest can be rebuilt. After the first load on the Apple M4 (2026-12-10), `data/` held 31 GB: FAERS 18 GB, DailyMed labels 2.9 GB, trials 376 MB, RxNorm 292 MB, recalls 48 MB, the rest Delta tables and the serving database ([setup.md](setup.md#4-data-directory)). The serving database does not follow `MEDSIGNAL_DATA_DIR`: see [Publishing from another folder](#publishing-from-another-folder).
- **Configuration:** paths and connections in `pipeline/src/main/resources/application.conf`, thresholds in `pipeline/src/main/resources/conf.d/<task>.conf`. Override with an environment variable or `-D<key>=<value>`, never by editing a committed file ([setup.md](setup.md#5-configuration)).
- **Secrets:** `MEDSIGNAL_SERVING_PASSWORD` (PostgreSQL only) and `OPENFDA_API_KEY` (optional) come from the environment. Never put them in a file in the repository.

### The run command

```sh
sbt "pipeline/runMain medsignal.run.Main run <daily|weekly|quarterly|full> [--as-of <quarter>] [--force] [--dry-run]"
```

| Option | Effect |
|---|---|
| `--dry-run` | Prints the ordered stage list and runs nothing |
| `--force` | Runs every stage of the plan even when its upstream stages found nothing new |
| `--as-of 2024Q3` | Passed to every stage as the as-of quarter. `incremental.faers` reads it and loads no quarter after it; the phase 6 stages `backtest.asof`, `backtest.scoring` and `advanced.classeffect` read it too |

The same entry point works under `spark-submit` with the jar built by `sbt pipeline/assembly`. This needs a Spark 4.0 installation on the machine (`spark-submit` on the path); sbt alone does not provide one. The jar leaves Spark and the Scala library out, because the installation supplies them:

```sh
sbt pipeline/assembly
spark-submit --class medsignal.run.Main pipeline/target/scala-2.13/medsignal-pipeline-assembly-0.1.0.jar run daily
```

The Docker Compose setup ([section 8](#8-docker-compose)) runs the pipeline this way, inside a Spark image.

A stage runs when one of its upstream stages did work, or when it is marked `always`. A run with nothing new prints `No new data: nothing to do.`

| Exit code | Meaning |
|---|---|
| 0 | Success, including nothing to do |
| 1 | Usage or registration error, for example `unknown cadence 'monthly'` |
| 2 | A stage failed, a quality check included. The console names it and ends with `Run stopped at <stage>. Later stages were not run.` |

Through `sbt runMain`, sbt exits with 1 for any non-zero code, a failed stage included; the 2 is seen under `spark-submit`. Read the console's last line rather than the exit code.

A good run prints one line per stage, then the totals. This is `run daily` on the full data on 2026-12-07, with no new label version (exit code 0, 70 s including sbt and Spark start-up):

```
run 20261207-104046-9b6ef1: daily, 9 stages
raw.formulary                ran      in=152 out=152 rejected=0 4.3s
raw.fda_warning              ran      in=22 out=22 rejected=0 1.4s
raw.labels                   ran      in=0 out=0 rejected=0 1.1s
clean.label_version          ran      in=11483 out=11473 rejected=10 10.5s
labeltext.extract            ran      in=0 out=0 rejected=0 0.5s
labeltext.eval               ran      in=0 out=25832 rejected=0 3.3s
labeltext.status             ran      in=159788 out=0 rejected=0 2.2s
results.label                ran      in=11473 out=11473 rejected=0 3.4s
quality.checks               ran      in=46 out=58 rejected=0 40.1s
total: in=182964 out=49010 rejected=10
```

The 10 rejects are infliximab label versions ([data issues](data-issues.md), row 17). That run was on `main` before the change feed (C4) and publish (A1) were merged. The daily plan now has 13 stages: the triage write-back (`triage.merge`, `triage.status`) and `changes.events` run before `quality.checks`, and `publish.serving` runs last ([section 3](#3-daily-run-labels)).

### Confirming a run

- Each stage writes a row to `data/ops/run_metrics`: rows in, out and rejected, duration, and the newest source date.
- The Pipeline health page (`http://localhost:8080/health.html`) shows the last run of each stage and the checks, once the run is published.

## 2. First load

1. Download FAERS, every quarter since 2014Q3, into `data/raw/faers`. The download is 2.9 GB zipped and 15.9 GB unpacked ([I1](results/I1.md)), and running it again downloads nothing new:

   ```sh
   sbt "pipeline/runMain medsignal.download.faers.FaersDownloader"
   ```

2. Download and convert the DailyMed labels:

   ```sh
   scripts/run-labels.sh
   ```

3. Build every table:

   ```sh
   sbt "pipeline/runMain medsignal.run.Main run full"
   ```

`run full` runs 37 stages (`run full --dry-run` on 2026-12-10), the last of them `publish.serving`. RxNorm, recalls and trials are fetched by their own stages (`raw.rxnorm`, `raw.recalls`, `raw.trials`). Medicare Part D files are placed by hand in `data/raw/partd`, because their link changes with each release; without them `raw.partd` loads nothing.

**Duration.** About 22 minutes on an Apple M4 with 16 GB, with the FAERS and label files already on disk (21 min 57 s on 2026-12-11, [C1](results/C1.md#full-run-timed-end-to-end-2026-12-11)). The slowest stages are `raw.faers` 648 s, `raw.trials` 127 s and `raw.rxnorm` 114 s.

## 3. Daily run (labels)

**When:** every morning.

**Commands:**

```sh
scripts/run-labels.sh
sbt "pipeline/runMain medsignal.run.Main run daily"
```

`scripts/run-labels.sh` runs first because the label reader is the Scala 3 `labels` module. It downloads new DailyMed versions and writes JSON Lines to `data/interchange/labels/`, which the pipeline then loads. The script stops with a non-zero exit code if either step fails, so the daily run never starts on half-written files.

**Stages:**
1. `raw.formulary`
2. `raw.fda_warning`
3. `raw.labels`
4. `clean.label_version`
5. `labeltext.extract`
6. `labeltext.eval`
7. `labeltext.status`
8. `results.label`
9. `triage.merge`
10. `triage.status`
11. `changes.events`
12. `quality.checks`
13. `publish.serving`

**A good run:** 108 s on the full data with no new label version, of which `publish.serving` 24 s ([C3](results/C3.md)). Before the publish stage it was 70 to 79 s (70 s on 2026-12-07, section 1). When there is no new label version, `raw.labels` and `labeltext.extract` load nothing (`in=0 out=0`).

**Confirm:**
- The `run_metrics` rows for `raw.labels` and `labeltext.extract`.
- New label versions appear on the Today page as `label_updated`.

## 4. Weekly run (recalls)

**When:** once a week.

**Command:**

```sh
sbt "pipeline/runMain medsignal.run.Main run weekly"
```

**Stages:**
1. `labeltext.status`
2. `raw.formulary`
3. `raw.fda_warning`
4. `raw.recalls`
5. `incremental.recalls`
6. `clean.recall`
7. `results.recall`
8. `triage.merge`
9. `triage.status`
10. `changes.events`
11. `quality.checks`
12. `publish.serving`

`raw.recalls` fetches recalls reported since the last run. `incremental.recalls` re-fetches every recall still open, by number, so a recall that closes without a new report date is seen too.

**A good run:** about 130 s ([C3](results/C3.md)). `incremental.recalls` re-checked 2,931 open recalls in 118 queries, taking 56 s.

**Confirm:**
- `raw.recalls` in `run_metrics` shows the newest report date.
- Opened and closed recalls appear on the Today page.

## 5. Quarterly run (new FAERS quarter)

**When:** after the FDA publishes a quarter, about two months after it ends.

**Commands:**

```sh
sbt "pipeline/runMain medsignal.download.faers.FaersDownloader"
sbt "pipeline/runMain medsignal.run.Main run quarterly"
```

To fetch one quarter only, add `--only 2026Q3` to the downloader.

**Stages** (`run quarterly --dry-run`, 2026-12-10):
1. `raw.formulary`
2. `raw.fda_warning`
3. `raw.rxnorm`
4. `incremental.faers`
5. `advanced.exposure`
6. `labeltext.status`
7. `advanced.classeffect`
8. `results.drug`
9. `triage.merge`
10. `triage.status`
11. `changes.events`
12. `quality.checks`
13. `publish.serving`

`incremental.faers` loads, oldest first, each downloaded quarter that the run manifest does not have: it merges the quarter's cases into the clean tables, applies its deleted-case list, and updates counts and signals ([C2](results/C2.md)). The FAERS stages of the full plan (`raw.faers`, `clean.case` and the others) run on the full cadence only. RxNorm is refreshed here (there is no monthly run). Labels are not read again: `labeltext.status` joins the stored labeled reactions to the new signals.

**A good run:** about 3.7 minutes for one quarter, derived from a run that loaded two quarters ([C2](results/C2.md)); the orchestrated `run quarterly` was not timed end to end.

**Confirm:**
- `data/ops/run_manifest` lists the new quarter; `incremental.faers` records it only after its last write.
- New signals appear on the Today page as `new_signal`.

## 6. Full rebuild

**When:** after a rule or threshold change that touches old data, or to recover from a damaged table.

```sh
sbt "pipeline/runMain medsignal.run.Main run full"
```

Under `full`, every stage reloads its whole source. FAERS and label files already on disk are not downloaded again, but `raw.recalls` and `raw.trials` fetch from their APIs again, and `raw.rxnorm` replaces the release. To start from nothing, delete everything under `data/` except `data/reference/`, then follow section 2.

## 7. Publish and start the app

**Publish** copies the formulary's result tables into the serving database in one transaction, so the app never sees half a run. It is the last stage of every cadence, after `quality.checks`.

Until the first publish, the app answers 503 and every page shows "The serving database is not published yet". To publish the current result tables without a run:

```sh
sbt "pipeline/runMain medsignal.common.StageRunner publish.serving --cadence full"
```

On the real data it served 2,523,130 rows ([A1](results/A1.md)). The publish needs `results/Drug`, `results/Signal` and `results/AdverseEventStat`; it stops before touching the database when they are missing, or when a drug has signals but no formulary row.

### Publishing from another folder

The serving database is an H2 file. Its default URL, `jdbc:h2:file:./data/serving/medsignal`, is relative to where sbt runs (the root of the checkout sbt was started in), and `MEDSIGNAL_DATA_DIR` does not move it. So a run with its data in another folder, or started from another checkout or worktree, publishes into that checkout's own `data/serving/`, and the app keeps serving the old file.

Set `MEDSIGNAL_SERVING_URL` as well as `MEDSIGNAL_DATA_DIR`, to one absolute path, for both the pipeline and the app. **The pipeline does not read `MEDSIGNAL_SERVING_URL` itself**: only the app and the Docker pipeline script do. Pass it to the pipeline as the system property `medsignal.serving.url`, through `JAVA_TOOL_OPTIONS`, because `run / fork := true` means `sbt -D...` does not reach the run:

```sh
export MEDSIGNAL_DATA_DIR=/big/disk/medsignal
export MEDSIGNAL_SERVING_URL="jdbc:h2:file:$MEDSIGNAL_DATA_DIR/serving/medsignal;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE"

# the pipeline: the property, through the forked JVM's environment
JAVA_TOOL_OPTIONS="-Dmedsignal.serving.url=$MEDSIGNAL_SERVING_URL" sbt "pipeline/runMain medsignal.run.Main run daily"

# the app: reads the environment variable
sbt app/run
```

Every JVM prints `Picked up JAVA_TOOL_OPTIONS: ...` when the setting is in effect.

**Start the app:**

```sh
sbt app/run
```

Then open `http://localhost:8080`. The five pages are:
- Today (`/`)
- Signals
- Drug drill-down (opened from a signal)
- Recalls
- Pipeline health

`/selftest.html` checks the pages' own functions.

**Stop the app** with Ctrl+C in the terminal of `sbt app/run`. If port 8080 is still taken afterwards (sbt runs the app in a separate, forked process, and a killed sbt can leave it running), find and stop that process: `lsof -i :8080`, then `kill <pid>`.

| Setting | Environment variable | Default |
|---|---|---|
| `medsignal.serving.url` | `MEDSIGNAL_SERVING_URL` | `jdbc:h2:file:./data/serving/medsignal;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE` |
| `medsignal.serving.user` | `MEDSIGNAL_SERVING_USER` | `sa` |
| `medsignal.serving.password` | `MEDSIGNAL_SERVING_PASSWORD` | empty for H2 |
| `medsignal.app.port` | `MEDSIGNAL_APP_PORT` | `8080` |

While it runs, the app holds one connection to an H2 file database open. `AUTO_SERVER=TRUE` lets the publish stage write to the same file from another process at the same time. Triage decisions are appended to `triage_event` in the serving database. The next run's `triage.merge` copies them into the pipeline and `triage.status` applies the latest decision to each signal, so a decision survives every run and rebuild ([A4](results/A4.md)).

## 8. Docker Compose

Only Docker is needed on the machine. From the repository root:

```sh
MEDSIGNAL_DATA_DIR=<data folder> docker compose up --build
```

This starts three containers: `db` (PostgreSQL, the serving database), `pipeline` (runs once under `spark-submit`: loads the formulary, then publishes) and `app` (port 8080, started only after `pipeline` has finished without error). Stop with Ctrl+C or `docker compose down`; `docker compose down -v` also deletes the serving database, triage decisions included.

**There is no sample data set.** The data folder must already hold the result tables (`results/Drug`, `results/Signal`, `results/AdverseEventStat`) from a run on the host. With an empty folder the pipeline loads the formulary, stops at the publish, and the app does not start ([A6](results/A6.md)).

Every setting, other pipeline runs in the container and how to look inside the database: [docker/README.md](../docker/README.md).

## 9. When a quality check fails

`quality.checks` runs after every data stage of a run, and before publish.

**What you see when a check fails:**
- The run stops with exit code 2.
- The console shows `quality.checks failed <check> <target>: <message>`, then `Run stopped at quality.checks. Later stages were not run.`
- Every check result of the run, passed and failed, is in `data/ops/check_result`. The Pipeline health page reads the serving database and shows the checks of the newest published run, failures first. A run that stopped here published nothing, so its checks are not on the page (read from the code of the page and the publish stage; not tried on a failed run).
- Nothing was published, so the app still serves the previous run.

A real failure, from the first daily run with new labels (2026-12-07, after `scripts/run-labels.sh` fetched 459 new label versions):

```
labeltext.extract            ran      in=1720 out=63457 rejected=34 7.7s
labeltext.eval               ran      in=0 out=26964 rejected=0 2.7s
labeltext.status             ran      in=159788 out=13789 rejected=0 3.9s
results.label                ran      in=11932 out=11932 rejected=0 3.4s
changes.events               ran      in=189921 out=51 rejected=0 4.5s
quality.checks               failed   rejects labeltext.extract: 1.98% of 1720 rows rejected (allowed 1%)
Run stopped at quality.checks. Later stages were not run.
```

The 34 rejects are label sections with empty text or a second copy of a section in the same version, which `labeltext.extract` drops by design (L1). The full load had a similar share (557 of 42,552, 1.3%, [L5](results/L5.md)). So the fix is a per-stage limit for `labeltext.extract` in `C5.conf`, with this reason in the pull request, and not a change to the data.

**The checks.** Thresholds are in `pipeline/src/main/resources/conf.d/C5.conf`.

| Check | Fails when | Find the cause | Usual fix |
|---|---|---|---|
| `schema` | A table's columns or types differ from its case class | The message names the column | A stage and its case class drifted apart: fix the stage, then `run full` |
| `row_count` | A table shrank by more than 5% or grew by more than 50% since the last run | Compare `rowsOut` in `run_metrics` with the previous run | A partial download or a changed source file: download again, then re-run |
| `rejects` | A stage rejected more than 1% of its input rows | `data/ops/rejects`, by `source` and `runId`; each row has the file, line, raw text and reason | A format change in the source: fix the reader. A known, accepted rate goes in `rejects.perStage` in `C5.conf`, with the reason in the pull request |
| `freshness` | The newest source date is older than allowed: FAERS 200 days, labels 7, recalls 14, RxNorm 200 | `newestSourceDate` in `run_metrics` | The download did not run or found nothing: run the download for that source |
| `keys` | A table has duplicated primary keys; `observed` is the number of duplicated keys | The message names the table and its key columns | A join that multiplies rows, or a merge key that is wrong: fix the stage, then `run full` |
| `extraction` | Extraction precision or recall on the checked set fell below the last accepted version | `data/ops/extraction_score` per extractor version | A rule or dictionary change made extraction worse: revert it or fix it, then re-run |

**Re-run:** after the fix, run the same cadence again with `--force`. Without it, a stage whose inputs were already loaded by the failed run finds nothing new and is skipped, and the stages after it are skipped too.

**Bypassing a check is not a fix.** Raising a threshold to pass a run hides the problem from the officer, whose page would then show wrong data as if it were right.

## 10. Other failures

| Symptom | Likely cause | What to do |
|---|---|---|
| Spark fails on Windows with `winutils.exe` or file permission errors | Spark does not run on native Windows | Use WSL2, with the clone inside the Linux file system ([setup.md](setup.md#windows-wsl2)) |
| `java.lang.OutOfMemoryError` during `run full` | The 4 GB heap set in `build.sbt` is too small for the machine's data, or WSL2 has too little memory | Close other programs; on WSL2 raise `memory=` in `.wslconfig` ([setup.md](setup.md#6-running-things)) |
| The FAERS download stops halfway | Network error or FDA site timeout | Run the downloader again. A quarter is recorded in `data/raw/faers/manifest.tsv` only when it is complete, so it fetches only what is missing |
| `scripts/run-labels.sh` exits non-zero | DailyMed download or conversion failed | Read the step it names; run it again. Do not run `run daily` before it succeeds |
| `raw.faers` rejects many rows, or fails, after a new quarter | The FDA changed a file's header | The reader finds columns by header name. Read the reasons in `data/ops/rejects` for that `file`, map the new column name in the FAERS reader (a `[Fix]` by its owner), then run `quarterly --force` |
| `Database may be already in use` from H2 | Two processes opened the serving file, one of them without `AUTO_SERVER=TRUE`. The publish stage adds that setting to an H2 file URL by itself, so it is the app's URL or a third program | Give the app the same file URL with `AUTO_SERVER=TRUE` (its default has it), or stop the app during the publish |
| `unknown cadence` with exit code 1 | A cadence other than daily, weekly, quarterly or full | There is no monthly run; RxNorm is refreshed by the quarterly and full runs |
| A stage name in a warning, "not a registered stage; ignored" | An `after` list names a stage that is not built yet | Harmless; the orchestrator orders by the stages that exist |

## 11. Adding a source

Four steps, from [ontology.md](ontology.md#extending-it). Nothing existing is edited.

1. **A raw reader, its case class and a stage file.** Write `pipeline/src/main/scala/medsignal/raw/<source>/`, with a stage registered by `pipeline/src/main/resources/stages/raw.<source>.conf` (`class`, `after`). Copy `raw/partd/`: a hand-placed file, read with TableParser, rejects counted.
2. **Map its drug names through `drug_xref`.** Resolve names in clean with `DrugIdentity.ensureResolved`, as `clean.recall` does for recall product text.
3. **One results object keyed by `rxcui`.** Define the case class in the package that writes it, and add the table to `tables` in `conf.d/C5.conf` so the checks cover it.
4. **A publisher under `publish/`**, if the app needs the table (A1).

## 12. Where to look

| What | Where |
|---|---|
| What each stage of each run did | `data/ops/run_metrics`; the Pipeline health page |
| Check results | `data/ops/check_result`; the Pipeline health page |
| Every rejected input row | `data/ops/rejects`: `source`, `file`, `line`, `raw`, `reason`, `runId` |
| Which files and quarters are loaded | `data/ops/run_manifest`; `data/raw/faers/manifest.tsv`; `data/raw/dailymed/manifest.tsv` |
| Extraction scores | `data/ops/extraction_score`; the Pipeline health page |
| Spark progress during a run | `http://localhost:4040` |
| The app's log | the console of `sbt app/run`; database errors are logged there and answered with a generic 500 |
| Known data problems and their size | [data-issues.md](data-issues.md) |
