# Demo script

> **Draft, not rehearsed.** Nithin's blocks (0 to 1, 10 to 13, 15 to 19), his answers and the Docker fallback were written on 2026-12-10 from the results notes on `main`, where publish (A1), Docker Compose (A6), the optimization log (C6) and the backtest (V2) now are; every number in them is in `docs/acceptance-report.md` or the results note named beside it. Zenish's blocks were checked on 2026-12-11 against the published serving database on Zenish's machine (daily run `20261211-005142-edd9e3`, after the label reload of PRs #23 and #25). The rehearsal is with both presenters, on the Docker Compose stack ([A6](results/A6.md)). Commands are copied from `docs/runbook.md`. Page names and what the pages show were updated on 2027-01-01 from the code; those changes were not rehearsed.

Presenters: **N** = Nithin (FAERS, identity, signals, runs, checks, optimization, backtest), **Z** = Zenish (labels, extraction, recalls, change feed, app).

**Example drug:** empagliflozin, `rxcui` 1545653, an SGLT2 inhibitor. The FDA warned about ketoacidosis for the class in 2015.
- **Labeled signal:** DIABETIC KETOACIDOSIS, 4,245 reports, passage from section "5.1 Diabetic Ketoacidosis in Patients with Type 1 Diabetes Mellitus and Other Ketoacidosis".
- **Unlabeled signal:** EUGLYCAEMIC DIABETIC KETOACIDOSIS, 2,205 reports, score 7.51, empagliflozin's top signal. It is unlabeled because the reader finds no match for the euglycaemic term in the label, and the synonym list (L2) has no entry for it. Say this aloud; it is a real limit of the rule-based reader.
- **The drill-down opens on the drug's top-scored reaction**, unless the address names a `term`. Since the score is IC025-based, that is EUGLYCAEMIC DIABETIC KETOACIDOSIS itself, so any link to empagliflozin opens on the story; the tabs below still name the term.

## Setup before the demo

1. Run these in a clean checkout on the demo machine:
   - `git clone https://github.com/snithinbabunaidu/MedSignal && cd MedSignal`
   - `. ~/tools/medsignal-env.sh` (JDK 21, sbt)
   - `sbt test` once, so the build is compiled and warm.
2. **Data state:** the full data under `data/`; the last `run daily` and `run weekly` succeeded and were published (`publish.serving` is the last stage of each). The demo machine must be the one that holds the label, recall and change tables. Nithin's laptop has the label tables (republished 2026-12-12) but no recall or change tables: there the Recalls page and the change list on This morning are empty. If the data folder is not `data/` of the demo checkout, set the serving URL too ([runbook, Publishing from another folder](runbook.md#publishing-from-another-folder)).
3. **Prepared label version:** hold back one new label version of a formulary drug, so that `scripts/run-labels.sh` fetches exactly that one live. Write its `setId`, version and drug here at rehearsal.
4. **Prepared failing check:** the setting `medsignal.quality.rejects.maxShare=-1`, passed as `JAVA_TOOL_OPTIONS`. `run / fork := true` means a plain `sbt -D...` does not reach the run. It makes the `rejects` check fail for every stage that read rows and has no limit of its own, whatever the data. The run publishes nothing; it does append its rows to `data/ops/run_metrics` and `data/ops/check_result`. Keep a second terminal in the repository folder with the command of block 15 to 16 typed and not yet run.
5. **App:** `sbt app/run` in its own terminal, started before the audience arrives. Sign in before the demo; on the first visit you create the first administrator. Decisions are recorded under the signed-in name.
6. **Browser tabs, in order:**
   - `http://localhost:8080/`
   - `http://localhost:8080/signals.html`
   - `http://localhost:8080/drug.html?rxcui=1545653&term=EUGLYCAEMIC+DIABETIC+KETOACIDOSIS`
   - `http://localhost:8080/drug.html?rxcui=1545653&term=DIABETIC+KETOACIDOSIS`
   - `http://localhost:8080/recalls.html`
   - `http://localhost:8080/health.html`
   - on GitHub, in this order: `docs/architecture-note.md`, `data/reference/drug_overrides.csv`, `docs/results/S2.md`, `docs/optimization-log.md`, `docs/results/V2.md`
7. **Terminal:** font size 20 or larger, in the repository folder, with the history cleared.
8. **Reset after a rehearsal:** for triage, note the signal dismissed in block 5 and set it back to open. The published database already holds one triage decision (2026-12-10); check it before the demo so the audience does not see a stray one. For the label version, remove it again, so the next run fetches it again. Write down the exact command at rehearsal.

## Outline

| Minute | Part | Presenter | Shows |
|---|---|---|---|
| 0 to 1 | Opening | N | The officer, her formulary, her three questions |
| 1 to 3 | What changed since yesterday | Z | This morning page: change events; Data health: newest data per stage |
| 3 to 6 | Reported but not on the label | Z | Signals page, filter unlabeled; drill-down: counts by quarter, score parts, "not found in sections searched"; one labeled signal with its highlighted passage |
| 6 to 8 | Active recalls | Z | Recalls page; open Class I; link to source |
| 8 to 10 | Triage | Z | Dismiss one signal with a note; it stays dismissed |
| 10 to 11 | Layers | N | The data flow diagram from the architecture note |
| 11 to 13 | Identity | N | `drug_xref`: one drug's raw names, the methods, the resolved share |
| 13 to 15 | Incremental run | Z | `scripts/run-labels.sh` then `run daily` with the prepared label version; only that version is extracted; a new change event appears; a second run loads nothing |
| 15 to 16 | A failing quality check | N | Run with the bad input; the run stops at `quality.checks`; nothing was published, so the Data health page still shows the last good run |
| 16 to 17 | Optimization log | N | One before and after from `docs/optimization-log.md`, and one thing that did not help |
| 17 to 19 | Backtest | N | `docs/results/V2.md`: share flagged before the FDA, median lead, one warning as an example, and the limits |
| 19 to 20 | Close | Z | Acceptance summary: met and not met; what was left out of the course version (any LLM step) and why |

## Script

### 0 to 1 · Opening (N)

- **Show:** the This morning page, without clicking yet.
- **Say:** "A hospital pharmacy safety officer watches the 152 drugs on her formulary. Each morning she asks three questions:
  - Which drugs have adverse events being reported that the label does not mention?
  - Which have an active recall?
  - What has changed since yesterday?

  MedSignal answers all three on this page and two clicks from it."

### 1 to 3 · What changed since yesterday (Z)

- **Click:** This morning (`/`), third question, "What changed since yesterday". Read the change list (if the data update is older than yesterday, open "Show what it found"). Then Data health (tab 6), "Last run per stage", column "Newest data".
- **Say:** "These are the change events since the last run. Here they are new label versions, and signals that became labeled because a new label version now names the reaction. A new recall or a newly opened signal shows up here the same way. FAERS is published quarterly, so 'since yesterday' is mostly labels and recalls. Data health shows the newest data of each stage and when it last ran; the limits per source are enforced by the freshness check."
- **The audience sees:** change events with the date of the data update, and the newest data per stage. In the published database of 2026-12-11: 249 `signal_labeled` events (reactions found on the new reference labels after the label reload) and 2 `recall_opened` events for that day. Re-read at rehearsal and say what is on the page.

### 3 to 6 · Reported but not on the label (Z)

- **Click:**
  - Signals. The filter "On the label" already reads "Not on the label". Find empagliflozin, EUGLYCAEMIC DIABETIC KETOACIDOSIS.
  - Open it from that row (tab 3 is the same page). It is the drug's top signal, so the drill-down opens on it.
  - Then click DIABETIC KETOACIDOSIS in the same list (tab 4 is the same page).
  - If an AI reading is published, the label evidence shows "The rules" and "The AI reader" side by side.
- **Say:**
  - "Every signal is ranked by a score, with all its parts shown: the 2 by 2 counts, PRR, chi-square and the lower bound of the odds ratio.
  - This one is unlabeled. The drill-down lists the sections we searched, so she can check that we looked.
  - The same drug's DIABETIC KETOACIDOSIS is labeled. Here is the passage from section 5.1, highlighted.
  - The euglycaemic form is a real gap of our reader: it finds no match for that term in the label, and the synonym list has no entry for it yet.
  - **Reports are not proof of cause.** A signal tells her what to read next, not what the drug does."
- **The audience sees:** counts by quarter, the score parts (2,205 reports for the euglycaemic term), the list of sections searched, then a highlighted passage (4,245 reports for DIABETIC KETOACIDOSIS). The trial evidence panel (V7) shows DIABETIC KETOACIDOSIS in 60 of 20,662 trial participants in 13 trials, example NCT02414958 ([V7](results/V7.md)). The label evidence is section 5.1 of the reference label, version 14.

### 6 to 8 · Active recalls (Z)

- **Click:** Recalls, then the tab "All FDA recalls" (open recalls only), and set Class to "Class I". Pick a card, then follow its link to the FDA record.
- **Say:** "Recalls come from openFDA's enforcement reports and are refreshed weekly. Each one is matched to the formulary drug by name and RxNorm. Class I is the most serious; 20 are ongoing for formulary drugs. The link goes to the FDA record, so she never has to trust our copy. This tab lists every open FDA recall, and those matched to the site's records say so, so nothing is hidden."
- Numbers from the published database of 2026-12-11: on the formulary, 20 Class I, 543 Class II and 47 Class III recalls are ongoing. Re-read at rehearsal.
- **The audience sees:** a recall card with its class, firm, product, reason, report date and the link to the FDA record.

### 8 to 10 · Triage (Z)

- **Click:** on the drill-down of one signal (not one of the two empagliflozin examples), type a note, then press Dismiss. The other two buttons are Review and Escalate.
- Reload the page; then find the same signal on the Signals page (set "Triage status" to Dismissed).
- **Say:** "Triage is hers. A dismissed signal stays dismissed after reload, and after the next pipeline run, because decisions are appended to their own table and never overwritten by a run."
- Decisions are appended to `triage_event` in the serving database; the next run's `triage.merge` and `triage.status` carry them into the signals, and a rebuild keeps them ([A4](results/A4.md)). At rehearsal, run once after a dismissal and check it is still dismissed: on Zenish's machine no decision has gone through a run yet (2026-12-11: `results.TriageDecision` does not exist, and its checks are skipped), so this claim is not yet seen on real data.
- **The audience sees:** the status change, kept after reload, with her note.

### 10 to 11 · Layers (N)

- **Show:** the flowchart in section 1 of `docs/architecture-note.md` on GitHub. Follow it left to right with the pointer.
- **Say:** "Everything you have seen so far is read from one small database. Behind it the data moves through three layers of Delta Lake tables, written by Spark stages in Scala.
  - Raw is each source as received. For FAERS that is 232 million lines from 49 quarterly files; 4 lines did not parse, and they are kept with the reason.
  - Clean is one row per real thing: 16.5 million cases, after follow-up versions and deleted cases are removed, with every drug name resolved to an RxNorm ingredient.
  - Results are the tables her questions need: 159,788 signals for the 152 formulary drugs.

  Only the results are published to the serving database, in one transaction, and the app reads only that database."
- **The audience sees:** the diagram, with the three layers between the sources and the app.
- **Numbers from:** [I2](results/I2.md) (lines, rejects), [S1](results/S1.md) (cases), [G3](results/G3.md) (signals).

### 11 to 13 · Identity (N)

- **Show:**
  1. `data/reference/drug_overrides.csv` on GitHub, lines 12 to 19: eight raw names of one drug, aspirin, each with `rxcui` 1191.
  2. `docs/results/S2.md` on GitHub, section "The table" (strings per method), then section "Criterion 2: formulary mentions".
- **Say:**
  - "FAERS drug names are free text: 558,045 distinct strings in 81 million drug rows. One table, `drug_xref`, maps each string to its RxNorm ingredient once, and every source joins through it.
  - Take aspirin. It arrives as ASPIRIN LYSINE, as LYSINE ACETYLSALICYLATE, and under the brands KARDEGIC and ASPEGIC. These eight names all go to one identifier, 1191.
  - Those eight are hand-written overrides, and overrides are the exception: 23 strings in all. 136,522 strings resolve through the FDA's own active-ingredient column, 10,316 match an RxNorm name exactly, and 36,142 match after dose, form and salt words are stripped. Every row records the method that resolved it.
  - 375,042 strings do not resolve. They are rare ones: together 5.69% of the drug rows. For the formulary drugs, 99.61% of mentions resolve, against a target of 95%.
  - What does not resolve is counted, not hidden. The top of that list is cosmetic products, vitamins, and drugs not sold in the United States, such as zopiclone."
- **The audience sees:** eight names with one identifier; the method table; 99.61%.
- **Numbers from:** [S2](results/S2.md). The same figures print from `sbt "pipeline/runMain medsignal.identity.IdentityReport"` (29 s after start-up); run it before the demo if a live terminal is wanted here. No command in the repository lists the raw names of one drug, which is why the override file is the example.

### 13 to 15 · Incremental run (Z)

- **Run:**

  ```sh
  scripts/run-labels.sh
  sbt "pipeline/runMain medsignal.run.Main run daily"
  ```

- **Say:**
  - "The label download fetched one new version, the one we held back.
  - The daily run extracts only that version. Look at `labeltext.extract`: one version in.
  - `changes.events` wrote one new `label_updated` event, `quality.checks` passed, and `publish.serving` put it on the This morning page. Reload it."
- The daily plan has 17 stages, the last `publish.serving`. The run took 70 to 80 s with no new label (runbook section 3); allow longer for sbt's start in front of an audience.
- **Then run** `sbt "pipeline/runMain medsignal.run.Main run daily"` again. `raw.labels` and `labeltext.extract` now show `in=0 out=0`: nothing new was read.
- **The audience sees:** the stage lines with small `in=` counts; one new event on This morning; a second run that loads nothing.

### 15 to 16 · A failing quality check (N)

- **Run:**

  ```sh
  JAVA_TOOL_OPTIONS=-Dmedsignal.quality.rejects.maxShare=-1 sbt "pipeline/runMain medsignal.run.Main run daily --force"
  ```

  Check at rehearsal that the check really fails this way. Through sbt, any failure exits 1; the run itself returns 2.
- **Timing:** a daily run takes 94 to 108 s on the Apple M4 ([C3](results/C3.md)), more than this block's minute. So start it in the second terminal at 15:00, speak for half a minute, present the optimization log while it runs, and come back to the terminal for 20 seconds at about 17:00, before the backtest. Start it only after the second run of block 13 to 15 has ended: two runs must not write the same data folder at once.
- **Say, at 15:00, while it starts:** "Checks run after the data stages and before publish: schema, row counts, keys, rejects, freshness and the extraction scores. This is a daily run with one threshold set so that no stage can meet it: the share of rejected rows it allows is below zero. It needs about a minute and a half, so we look at it again after the next block."
- **Say, at about 17:00, on the terminal:** "The run stopped at the checks. Publish is the stage after them, so it never ran. The health page still shows the last good run, and she keeps yesterday's numbers instead of wrong ones."
- **Click:** Data health (tab 6). It reads the published database, so it shows the last published run (the one of block 13 to 15, if that run published), not the failed one. The failed results are in `data/ops/check_result`.
- **The audience sees:** `quality.checks               failed   rejects raw.formulary: 0% of 152 rows rejected (allowed -100%)` (one such line for each stage that read rows), then `Run stopped at quality.checks. Later stages were not run.`; the health page unchanged.
- **Not yet verified:** the lines above are how the same setting failed on 2026-12-03 with 77 formulary rows ([C5](results/C5.md)). That the health page does not show a failed run is read from the code (the page reads `check_result` from the serving database, which only publish fills); confirm both at rehearsal.

### 16 to 17 · Optimization log (N)

- **Show:** `docs/optimization-log.md` on GitHub: the "Results" table, then the table under "What did not help".
- **Say:**
  - "One pipeline, FAERS text to the count table, measured before and after each change: three runs each, the median reported, on the newest 8 of our 49 quarters.
  - The biggest gain: write raw once as Delta tables partitioned by quarter, and read only the columns a stage needs. 198 seconds became 60, which is 70% less. It is not free: the one-off write takes 172 seconds, so it pays from the second rebuild on.
  - Broadcast joins for the two small tables cut the shuffle by 43%, and the time by 1.3 seconds.
  - What did not help: keeping the inputs in memory made it 8% slower. And 16 shuffle partitions were the fastest setting on 8 quarters, by 14%, and the one that runs out of memory on all 49. We did not adopt it.
  - Every variant gave the same 1,495,237 rows. A faster run with a different output would not be an optimization."
- **The audience sees:** steps 0 to 3 with their times, and the two rows that did not help.
- **Numbers from:** [C6](results/C6.md) and the log itself.
- **Then:** back to the second terminal for the end of block 15 to 16.

### 17 to 19 · Backtest (N)

- **Show:** `docs/results/V2.md` on GitHub: the table under "Measured with labels", then the row `2015-sglt2-ketoacidosis` in the table below it, then "Limits".
- **Say:**
  - "The question: would MedSignal have flagged known FDA warnings before the FDA issued them? We took 22 warnings from 2015 to 2025 and rebuilt the signals as they stood at the end of each of the 49 quarters.
  - A warning counts as flagged early when the pair passes the statistical screen and is not on the label at that time, at least one quarter before the FDA's warning. 17 of the 22 were: 77.3%, against a target of 60%. The median lead over those 17 is 16 quarters, against a target of 2.
  - Read that lead with care. For 9 of the 17 the first flag is 2014Q3, which is where our data starts. Their lead is the distance from the start of the data to the warning, not the moment the signal could first have been seen.
  - The example is the one from the app: SGLT2 inhibitors and ketoacidosis. The FDA warned in 2015Q2. Canagliflozin with diabetic ketoacidosis is flagged and not on the label in 2014Q3, three quarters earlier, and that is our first quarter.
  - Five were not flagged before the FDA. Two were already on the label when they first passed the screen. Two never pass the screen: naproxen with oligohydramnios and lamotrigine with arrhythmia. One, canagliflozin with amputation, was first flagged in the quarter of the warning itself. And 22 warnings is a small sample: one warning is 4.5 points."
- **The audience sees:** 17 of 22 against the 60% target; the median lead of 16 quarters; the nine that start in 2014Q3; the limits.
- **Numbers from:** V2's "Measured with labels" section ([results/V2.md](results/V2.md), on `main` through pull request 37), measured on Zenish's machine, which has the label tables.

### 19 to 20 · Close (Z)

- **Show:** the Summary of `docs/acceptance-report.md`.
- **Say:**
  - "Here are the criteria we met and the ones we did not, with the numbers. Two of mine are honest misses: the interaction ranking's top 50 pairs are not named in any label, 0 against 3.1% for random pairs, because they are report clusters rather than interactions; and extraction: on labels the reader was not developed on, precision is 89.5% against a target of 90% and recall 78.6% against 75%. Pages answer in 70 ms at the 95th percentile on the real data.
  - In the course version we left out any LLM step in the pipeline. Every labeled or unlabeled decision has to be traceable to a passage or a list of sections, and the reader is scored against a reference set, whose annotations were generated by AI, not by people. A rule-based reader gives that; it misses wording it does not know, as you saw with euglycaemic ketoacidosis."

## Fallbacks

| Live step | If it fails |
|---|---|
| App does not start or a page errors | Use screenshots of every page, kept outside the repository (the A3 screenshots are a start: `docs/results/A3/`) |
| `run-labels.sh` or `run daily` fails or is slow | Show the saved terminal log of the rehearsal run and move on |
| Failing check does not fail | Show the real failure in `docs/runbook.md` section 9 (rejects of `labeltext.extract`, 1.98%) |
| Demo machine fails | On the other laptop: `MEDSIGNAL_DATA_DIR=<data folder> docker compose up --build`, then `docker/smoke.sh`. Start it before the demo: the first start takes 106 s, of which about 71 s is the publish, and later starts 54 s ([A6](results/A6.md)). The data folder must already hold the result tables; there is no sample data set. On Nithin's laptop there are no recalls or change events, and Docker Desktop needs two folders renamed after each restart (A6, last section). Not yet run on Zenish's laptop |
| Drill-down opens on another reaction | It was opened without `term` and the scores have moved: click EUGLYCAEMIC DIABETIC KETOACIDOSIS in the reaction list |

## Questions to prepare

| Question | Answer (at most three sentences) | Answers |
|---|---|---|
| Why no LLM for reading labels, and what does the rule-based reader miss? | The rules still decide. An AI second reader was added after the course; it only raises doubts for a pharmacist ([E11](results/E11.md)). Every decision must point to a passage or a list of sections and be scored against a checked set, and rules make that exact and repeatable. The reader misses wording outside its dictionary (for example "euglycaemic diabetic ketoacidosis") and mentions spread across sentences. A curated synonym list closes part of the first: adding 39 rows raised recall on the development labels from 76.4% to 81.6%. | Z |
| Is a signal proof that the drug causes the reaction? | No. Reports are not proof of cause: they are unverified, duplicated, and shaped by publicity and by who reports. A signal says which pairs are reported more than expected, so the officer knows what to review. | N |
| Why PRR with chi-square, and why rank by the lower bound of the odds ratio? | PRR of at least 2 with chi-square of at least 4 and at least 3 cases is the standard screening rule; 159,788 pairs pass it (G3). We no longer rank by the lower bound of the odds ratio: it put terms that are hardly ever reported without the drug at the top, and 1 known FDA warning in the top 100. The score is now IC025, the lower end of the 95% interval of the information component, chosen by a rule fixed before the numbers were seen: 6 known warnings in the top 100 (G4). | N |
| How do you know the incremental result equals a full rebuild? | A two-way row comparison found no differing row in any of the seven clean and result tables: 47 quarters loaded the full way and two loaded incrementally, against a full rebuild of all 49 (C2); a test does the same with three fixture quarters loaded one by one. One caveat: a drug name is resolved once, when it first appears, so against a rebuild that resolves every name in one go 5,391 of 159,788 signal rows differ. A full rebuild removes that difference. | N |
| What share of drug names did not resolve, and what happens to them? | 5.69% of the FAERS drug rows (4,622,797 of 81,180,606) carry a name that does not resolve; for formulary drugs it is 0.39% of mentions (S2). An unresolved name stays in `drug_xref` with the method `none` and is counted. A suspect drug with such a name is left out of the counts: 967,357 rows, which leaves 159,227 cases (0.96%) with no suspect drug (S3). | N |
| How is a case counted once when FAERS sends follow-ups? | Only the highest version of each case is kept: 2,795,556 of 19,422,742 DEMO rows are older versions and are removed (S1). The case stays in the quarter in which it was first received, so a follow-up does not move it. The 94,739 cases on the FDA's deleted lists are removed as well. | N |
| What is the extraction precision and recall, and on how many labels? | On 20 labels not used to develop the reader, precision 89.5% (target 90%) and recall 78.6% (target 75%); on the 50 labels we developed on, 92.6% and 83.9%. The reference annotations were generated by AI, not by people, so this is agreement with them rather than with a human answer key. | Z |
| How long does a full rebuild take, and what was the biggest speed-up? | A full rebuild takes about 22 minutes: 21 min 57 s for `run full` on an Apple M4 with 10 cores, all 38 stages, checks passed and published (C1); one new quarter takes about 3.7 minutes (C2), and a daily run with new labels 92 s (C3). The biggest speed-up was writing raw as Delta tables by quarter and reading only the columns needed: 198.0 s to 59.9 s on 8 quarters (C6). | N |
| Why three modules and two Scala versions? What did TableParser and XmlDoc each do? | Spark 4 needs Scala 2.13, so the pipeline is 2.13; XmlDoc is published for Scala 3 only, so the label reader is Scala 3, and the modules exchange files and tables, not classes. TableParser parses the delimited files into case classes in the pipeline: FAERS quarters, RxNorm, Part D, the formulary and the FDA warning list. XmlDoc reads the DailyMed label XML into sections and plain text in the `labels` module. | Z |
| Which criteria were not met, and why? | 12 (interactions) is not met: the top pairs are report clusters, not interactions (V5). 5 (extraction) is not met: on unseen labels precision is half a point short, and the checked set has too few negated mentions to pass. **Read Nithin's rows from the acceptance report summary** at demo time. | Z |
| What would you do with another month? | Check a sample of the reference annotations by hand; improve the reading of boxed warnings, then measure again on new labels; publish to PostgreSQL rather than H2. **Agree the list together.** | Z |
