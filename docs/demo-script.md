# Demo script

> **Draft, not rehearsed.** Written before publish (A1), Docker Compose (A6), the optimization log (C6) and the backtest (V2) exist. Blocks that depend on them are marked **needs X**. Their numbers come from the stand-in serving database used for A3 and A5, so check each one against `docs/acceptance-report.md` after A1 publishes a real run. Commands are copied from `docs/runbook.md`.

Presenters: **N** = Nithin (FAERS, identity, signals, runs, checks, optimization, backtest), **Z** = Zenish (labels, extraction, recalls, change feed, app).

**Example drug:** empagliflozin, `rxcui` 1545653, an SGLT2 inhibitor. The FDA warned about ketoacidosis for the class in 2015.
- **Labeled signal:** DIABETIC KETOACIDOSIS, passage from section "5.1 Diabetic Ketoacidosis in Patients with Type 1 Diabetes Mellitus and Other Ketoacidosis".
- **Unlabeled signal:** EUGLYCAEMIC DIABETIC KETOACIDOSIS. It ranks first for the drug. It is unlabeled because the dictionary does not yet map the euglycaemic term to the label's wording (synonym file L2). Say this aloud; it is a real limit of the rule-based reader.

## Setup before the demo

1. Run these in a clean checkout on the demo machine:
   - `git clone https://github.com/snithinbabunaidu/MedSignal && cd MedSignal`
   - `. ~/tools/medsignal-env.sh` (JDK 21, sbt)
   - `sbt test` once, so the build is compiled and warm.
2. **Data state:** the full data under `data/`; the last `run daily` and `run weekly` succeeded and were published (**needs A1**).
3. **Prepared label version:** hold back one new label version of a formulary drug, so that `scripts/run-labels.sh` fetches exactly that one live. Write its `setId`, version and drug here at rehearsal.
4. **Prepared failing check:** the setting `medsignal.quality.rejects.maxShare=-1`, passed as `JAVA_TOOL_OPTIONS`. `run / fork := true` means a plain `sbt -D...` does not reach the run. It makes the `rejects` check fail on any stage, whatever the data. It changes nothing on disk.
5. **App:** `sbt app/run` in its own terminal, started before the audience arrives.
6. **Browser tabs, in order:**
   - `http://localhost:8080/`
   - `http://localhost:8080/signals.html`
   - `http://localhost:8080/drug.html?rxcui=1545653&term=EUGLYCAEMIC%20DIABETIC%20KETOACIDOSIS`
   - `http://localhost:8080/drug.html?rxcui=1545653&term=DIABETIC%20KETOACIDOSIS`
   - `http://localhost:8080/recalls.html`
   - `http://localhost:8080/health.html`
   - `docs/architecture-note.md`, `docs/optimization-log.md` and `docs/results/V2.md` on GitHub
7. **Terminal:** font size 20 or larger, in the repository folder, with the history cleared.
8. **Reset after a rehearsal:** for triage, note the signal dismissed in block 5 and set it back to open. For the label version, remove it again, so the next run fetches it again. Write down the exact command at rehearsal.

## Outline

| Minute | Part | Presenter | Shows |
|---|---|---|---|
| 0 to 1 | Opening | N | The officer, her formulary, her three questions |
| 1 to 3 | What changed since yesterday | Z | Today page: change events, freshness per source |
| 3 to 6 | Reported but not on the label | Z | Signals page, filter unlabeled; drill-down: counts by quarter, score parts, "not found in sections searched"; one labeled signal with its highlighted passage |
| 6 to 8 | Active recalls | Z | Recalls page; open Class I; link to source |
| 8 to 10 | Triage | Z | Dismiss one signal with a note; it stays dismissed |
| 10 to 11 | Layers | N | The data flow diagram from the architecture note |
| 11 to 13 | Identity | N | `drug_xref`: one drug's raw names, the methods, the resolved share |
| 13 to 15 | Incremental run | Z | `scripts/run-labels.sh` then `run daily` with the prepared label version; only that version is extracted; a new change event appears; a second run does nothing |
| 15 to 16 | A failing quality check | N | Run with the bad input; exit code 2; Pipeline health page shows the failed check; nothing was published |
| 16 to 17 | Optimization log | N | One before and after from `docs/optimization-log.md`, and one thing that did not help |
| 17 to 19 | Backtest | N | `docs/results/V2.md`: share flagged before the FDA, median lead, one warning as an example, and the limits |
| 19 to 20 | Close | Z | Acceptance summary: met and not met; what was left out (any LLM step) and why |

## Script

### 0 to 1 · Opening (N)

- **Show:** the Today page, without clicking yet.
- **Say:** "A hospital pharmacy safety officer watches about a hundred drugs on her formulary. Each morning she asks three questions:
  - Which drugs have adverse events being reported that the label does not mention?
  - Which have an active recall?
  - What has changed since yesterday?

  MedSignal answers all three on this page and two clicks from it."

### 1 to 3 · What changed since yesterday (Z)

- **Click:** Today (`/`). Read the change list, then the freshness per source.
- **Say:** "These are the change events since yesterday's run: new recalls, new label versions and signals that crossed the threshold. FAERS is published quarterly, so 'since yesterday' is mostly recalls and labels; the page says so. Freshness shows the newest data of each source and when it was last loaded; the limits per source are enforced by the freshness check."
- **The audience sees:** change events with their dates, and freshness per source.

### 3 to 6 · Reported but not on the label (Z)

- **Click:**
  - Signals, then set the labeled filter to unlabeled. Find empagliflozin, EUGLYCAEMIC DIABETIC KETOACIDOSIS.
  - Open it (tab 3).
  - Then open DIABETIC KETOACIDOSIS for the same drug (tab 4).
- **Say:**
  - "Every signal is ranked by a score, with all its parts shown: the 2 by 2 counts, PRR, chi-square and the lower bound of the odds ratio.
  - This one is unlabeled. The drill-down lists the sections we searched, so she can check that we looked.
  - The same drug's DIABETIC KETOACIDOSIS is labeled. Here is the passage from section 5.1, highlighted.
  - The euglycaemic form is a real gap of our reader: the word 'euglycaemic' is not yet mapped to the label's wording. The hand-written synonym list closes it.
  - **Reports are not proof of cause.** A signal tells her what to read next, not what the drug does."
- **The audience sees:** counts by quarter, the score parts, the list of sections searched, then a highlighted passage.

### 6 to 8 · Active recalls (Z)

- **Click:** Recalls, filter to ongoing, open a Class I recall, then follow its link to the FDA source.
- **Say:** "Recalls come from openFDA's enforcement reports and are refreshed weekly. Each one is matched to the formulary drug by name and RxNorm. Class I is the most serious. The link goes to the FDA record, so she never has to trust our copy."
- **The audience sees:** a recall with its drug name, class, status and source link.

### 8 to 10 · Triage (Z)

- **Click:** on the drill-down of one signal, type a note, then press Dismiss.
- Reload the page; then find the same signal on the Signals page.
- **Say:** "Triage is hers. A dismissed signal stays dismissed after reload, and after the next pipeline run, because decisions are appended to their own table and never overwritten by a run."
- **The audience sees:** the status change, kept after reload, with her note.

### 10 to 11 · Layers (N)

- **Show:** the flowchart in `docs/architecture-note.md`.
- **Say:** "The data moves through raw, clean and results layers in Delta Lake, written by Spark stages in Scala. Only the results are published to the serving database, in one transaction. The app reads only that database."

### 11 to 13 · Identity (N)

- **Show:** `drug_xref` for one drug: its raw FAERS names, the method that resolved each, and the resolved share. **Needs N's numbers from S2.**
- **Say:** "FAERS drug names are free text. We resolve them to RxNorm, and record the method used and the share that did not resolve."

### 13 to 15 · Incremental run (Z)

- **Run:**

  ```sh
  scripts/run-labels.sh
  sbt "pipeline/runMain medsignal.run.Main run daily"
  ```

- **Say:**
  - "The label download fetched one new version, the one we held back.
  - The daily run extracts only that version. Look at `labeltext.extract`: one version in.
  - `changes.events` wrote one new `label_updated` event, and it is on the Today page now."
- **Then run** `sbt "pipeline/runMain medsignal.run.Main run daily"` again. It ends with: `No new data: nothing to do.`
- **The audience sees:** the stage lines with small `in=` counts; one new event on Today; a second run that does nothing.

### 15 to 16 · A failing quality check (N)

- **Run:**

  ```sh
  JAVA_TOOL_OPTIONS=-Dmedsignal.quality.rejects.maxShare=-1 sbt "pipeline/runMain medsignal.run.Main run daily --force"
  ```

  Check at rehearsal that the check really fails this way. Through sbt, any failure exits 1; the run itself returns 2.
- **Say:** "Checks run after every data stage and before publish. This one failed. The run stopped, the app still serves the previous run, and the failure is on the Pipeline health page with the threshold and the observed value."
- **Click:** Pipeline health (tab 6).
- **The audience sees:** `quality.checks failed rejects ...` and `Run stopped at quality.checks. Later stages were not run.`; the failed check at the top of the health page.

### 16 to 17 · Optimization log (N) — needs C6

- **Show:** one before and after from `docs/optimization-log.md`, and one change that did not help.

### 17 to 19 · Backtest (N) — needs V2

- **Show:** `docs/results/V2.md`. Point to:
  - the share of known FDA warnings flagged before the FDA;
  - the median lead;
  - one warning as an example (the SGLT2 ketoacidosis warning of 2015, if it is in the set);
  - the small-sample limit.

### 19 to 20 · Close (Z)

- **Show:** the Summary of `docs/acceptance-report.md`.
- **Say:**
  - "Here are the criteria we met and the ones we did not, with the numbers.
  - We left out any LLM step. Every labeled or unlabeled decision has to be traceable to a passage or a list of sections, and checked against a hand-annotated set. A rule-based reader gives that; it misses wording it does not know, as you saw with euglycaemic ketoacidosis."

## Fallbacks

| Live step | If it fails |
|---|---|
| App does not start or a page errors | Use screenshots of every page, kept outside the repository (the A3 screenshots are a start: `docs/results/A3/`) |
| `run-labels.sh` or `run daily` fails or is slow | Show the saved terminal log of the rehearsal run and move on |
| Failing check does not fail | Show the real failure in `docs/runbook.md` section 9 (rejects of `labeltext.extract`, 1.98%) |
| Demo machine fails | `docker compose up` on the other laptop (**needs A6**) |

## Questions to prepare

| Question | Answer (at most three sentences) | Answers |
|---|---|---|
| Why no LLM for reading labels, and what does the rule-based reader miss? | Every decision must point to a passage or a list of sections and be scored against a checked set, and rules make that exact and repeatable. The reader misses wording outside its dictionary (for example "euglycaemic diabetic ketoacidosis") and mentions spread across sentences. The synonym list is written by hand, from the labels, to close the first. | Z |
| Is a signal proof that the drug causes the reaction? | No. Reports are not proof of cause: they are unverified, duplicated, and shaped by publicity and by who reports. A signal says which pairs are reported more than expected, so the officer knows what to review. | N |
| Why PRR with chi-square, and why rank by the lower bound of the odds ratio? | PRR with chi-square is the standard screening rule used by regulators. The lower bound of the odds ratio penalises pairs with few reports, so a pair with 3 cases does not outrank one with 3,000. | N |
| How do you know the incremental result equals a full rebuild? | Criterion 4: the result tables after loading quarters one by one are compared row for row with a full rebuild (C2). **Fill in with C2's result.** | N |
| What share of drug names did not resolve, and what happens to them? | **Fill in with S2's unmatched rate.** Unresolved mentions are kept with their raw name and counted, not dropped. | N |
| How is a case counted once when FAERS sends follow-ups? | Only the latest version of each case is kept. **N: confirm wording against S3.** | N |
| What is the extraction precision and recall, and on how many labels? | **Fill in from L7** (target: precision at least 90%, recall at least 75%, on 50 checked labels). Until L6 and L7 are done, say "not measured" and why. | Z |
| How long does a full rebuild take, and what was the biggest speed-up? | **Fill in from C2 and C6.** The daily run took 79 s on an Apple M4 with 10 cores. | N |
| Why three modules and two Scala versions? What did TableParser and XmlDoc each do? | Spark 4 needs Scala 2.13, so the pipeline is 2.13. The label reader and the app are Scala 3. **Fill in the TableParser and XmlDoc roles in one line each.** | Z |
| Which criteria were not met, and why? | **Read from the acceptance report summary** at demo time. | Z |
| What would you do with another month? | Write the full synonym list and re-run extraction; publish to PostgreSQL rather than H2; add a second disproportionality method to compare rankings. **Agree the list together.** | Z |
