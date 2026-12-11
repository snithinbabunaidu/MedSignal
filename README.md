# MedSignal

A medication safety signal monitor for a hospital pharmacy, built with Scala and Apache Spark.

CSYE 7200 Big-Data Systems Engineering Using Scala, Fall 2026 (Professor Robin Hillyard).

## What it does

A pharmacy safety officer watches a formulary of 152 drugs. MedSignal gives them one page that answers three questions each morning:

1. Which drugs have adverse events being reported that the label does not mention?
2. Which drugs have an active recall?
3. What has changed since yesterday?

Every flag links to the report counts and the exact label passage behind it. Reports are not proof of cause: a signal is a prompt for review.

## Quick start with Docker

Only Docker is needed. It starts the serving database (PostgreSQL), one pipeline run that publishes into it, and the app on `http://localhost:8080`:

```sh
MEDSIGNAL_DATA_DIR=<data folder> docker compose up --build
```

**It needs a data folder that already holds the result tables** from a run from source (below). There is no sample data set in the repository, so on a new machine with no data the pipeline stops at the publish and the app does not start. Settings and other runs: [docker/README.md](docker/README.md).

## Quick start from source

Prerequisites: Git, JDK 21 and an sbt 1.x launcher, on Linux, macOS, or Windows through WSL2. [docs/setup.md](docs/setup.md) has the install steps and the data folder layout.

```sh
git clone https://github.com/snithinbabunaidu/MedSignal.git
cd MedSignal
sbt test
```

`sbt test` ends with one `All tests passed.` per module; `app` reports one test canceled, the latency test, which runs only against a running app.

Load the data and build every table. There is no small or sample run: the first load fetches every source. FAERS alone is 2.9 GB zipped ([I1](docs/results/I1.md)); after the first load `data/` held 31 GB on disk (FAERS 18 GB, DailyMed labels 2.9 GB, trials, RxNorm and recalls under 1 GB together). See [the runbook](docs/runbook.md#2-first-load):

```sh
sbt "pipeline/runMain medsignal.download.faers.FaersDownloader"
scripts/run-labels.sh
sbt "pipeline/runMain medsignal.run.Main run full"
```

Start the app and open `http://localhost:8080`:

```sh
sbt app/run
```

The app reads the serving database that the last stage of every run, `publish.serving`, fills. Before the first run has published, every page shows "The serving database is not published yet". Stop the app with Ctrl+C. If the data is not in `data/` of this checkout, read [Publishing from another folder](docs/runbook.md#publishing-from-another-folder) first.

## How it works

FAERS, RxNorm, DailyMed labels and openFDA recalls are parsed into Delta Lake tables in three layers: raw (as received), clean (one row per real thing, every drug resolved once to an RxNorm `rxcui`) and results (the ontology: `Drug`, `Label`, `LabeledReaction`, `AdverseEventStat`, `Signal`, `Recall`, `ChangeEvent`, `TriageDecision`). Signals are ranked by disproportionality statistics. Labels are read by a rule-based dictionary matcher with negation rules, with no LLM or other AI step, so every result stores the sentence it came from. A publish step copies the formulary's results into a small database that an http4s API and five web pages read.

One page with both diagrams: [docs/architecture-note.md](docs/architecture-note.md). The full design: [docs/architecture.md](docs/architecture.md).

## Modules

| Module | Scala | Purpose |
|---|---|---|
| `labels` | 3.9 | Downloads DailyMed labels and reads their XML with [XmlDoc](https://github.com/rchillyard/XmlDoc); writes JSON Lines for the pipeline |
| `pipeline` | 2.13 | Spark 4.0 stages on Delta Lake; [TableParser](https://github.com/rchillyard/TableParser) 1.7 for delimited files |
| `app` | 3.9 | http4s API and the web pages; no Spark dependency |

Spark is published for Scala 2.13 only and XmlDoc for Scala 3.9 only, so the modules exchange files and database tables, not classes.

## Running it

| Cadence | Command | When |
|---|---|---|
| Daily | `scripts/run-labels.sh`, then `sbt "pipeline/runMain medsignal.run.Main run daily"` | New label versions |
| Weekly | `sbt "pipeline/runMain medsignal.run.Main run weekly"` | Recall updates |
| Quarterly | FAERS download, then `sbt "pipeline/runMain medsignal.run.Main run quarterly"` | A new FAERS quarter |
| Full | `sbt "pipeline/runMain medsignal.run.Main run full"` | First load or a rebuild |

Every command, what it prints, how long it takes and what to do when it fails: [docs/runbook.md](docs/runbook.md).

## Results

Every acceptance criterion, its number and whether it is met: [docs/acceptance-report.md](docs/acceptance-report.md) (a draft until both engineers have checked each other's rows). Among them:

- 99.61% of formulary drug mentions in FAERS resolve to an ingredient ([S2](docs/results/S2.md)).
- A daily run takes 94 to 108 s and a weekly run 130 s on the full data ([C3](docs/results/C3.md)).
- 100% of 4,800 measured page requests finish under one second on the real published database ([A5](docs/results/A5.md)).
- The top 50 drug pairs of the interaction ranking are not confirmed by labels more often than random pairs (0 of 50): criterion 12 is not met ([V5](docs/results/V5.md)).

## Limits

- **Reports are not proof of cause.** FAERS holds voluntary reports. A signal says a reaction is reported more often with a drug than expected, not that the drug caused it.
- **FAERS changes once a quarter.** Most daily changes are label updates and recalls.
- **No count of patients exposed.** Rates per patient are not possible from FAERS alone ([data issues](docs/data-issues.md), row 15).

## Documentation

| Document | Contents |
|---|---|
| [Setup](docs/setup.md) | Prerequisites, data folder, configuration |
| [Runbook](docs/runbook.md) | Every run, every routine problem |
| [Architecture note](docs/architecture-note.md) | One page: data flow, ontology, the four decisions |
| [Architecture](docs/architecture.md) | Layers, modules, the decisions that matter |
| [Ontology](docs/ontology.md) | Results objects, keys and links |
| [Pipeline specification](docs/pipeline-spec.md) | Each stage: inputs, rules, outputs, tests |
| [Functional design](docs/functional-design.md) | Monoids, functors, monads and laws in the pipeline |
| [Data sources](docs/data-sources.md) | Where each source comes from, format, cadence |
| [Data issues](docs/data-issues.md) | Known problems in the data, how each is handled, and its measured size |
| [Acceptance criteria](docs/acceptance-criteria.md) | The numbers we measure and report |
| [Project plan](docs/project-plan.md) | Scope, phases, who does what, risks |
| [Backlog](docs/backlog/backlog.md) | All tasks with owner, dependencies and exit condition |
| [Task results](docs/results/) | What each task measured |

## Contributing

Branches, commit messages, pull requests and the definition of done: [CONTRIBUTING.md](CONTRIBUTING.md) and [docs/branching.md](docs/branching.md).

## Team

Two engineers. Nithin Naidu owns FAERS, drug identity, signals, the backtest, the ranking model, the run orchestrator, the quality checks, the publish job and deployment. Zenish owns labels, recalls, the change feed, the API, the web pages, CI and the setup guide. The formulary, the FDA warning list, the checked set and delivery are shared.
