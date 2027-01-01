# MedSignal: architecture note

MedSignal tells a hospital pharmacy's safety officer, each morning, which formulary drugs have adverse events their label does not mention, which have an open recall, and what changed since the last run.

## 1. Data flow

```mermaid
flowchart LR
  F[FAERS] --> TP[TableParser in Spark]
  R[RxNorm, Part D, formulary, FDA warning list] --> TP
  D[DailyMed labels] --> XD[labels module, XmlDoc]
  E[openFDA recalls, trials] --> SJ[Spark JSON reader]
  TP --> RAW[(raw)]
  XD -->|JSON Lines| RAW
  SJ --> RAW
  RAW --> CL[(clean)]
  CL --> RS[(results)]
  RS -->|publish| DB[(serving DB)]
  DB --> API[http4s API]
  API --> UI[web pages]
  API -.->|triage decisions| DB
  DB -.->|triage, next run| RS
```

Raw holds each source as received, and every line that fails to parse is kept in `ops.rejects` with its reason. Clean holds one row per real thing (case, label version, recall) with each drug name resolved to an `rxcui` where one exists: a combination gives one row per ingredient, and 48.6% of recalls have none ([S5](results/S5.md)). Results hold the ontology below, one case class per table with unique keys. All three are Delta Lake tables.

## 2. Ontology

```mermaid
erDiagram
  Drug ||--o{ Label : has
  Label ||--o{ LabeledReaction : lists
  Drug ||--o{ AdverseEventStat : "reported with"
  Drug ||--o{ Signal : shows
  Signal }o--o| LabeledReaction : "decided by"
  Signal ||--o{ TriageDecision : "triaged by"
  Drug ||--o{ Recall : "subject of"
  Drug ||--o{ ChangeEvent : about
```

Objects link by `rxcui`, the RxNorm ingredient identifier; a recall or a change event may have none, and a labeled reaction links through its label (`setId` and version). The phase 6 analyses (history, backtest, class and interaction signals, exposure, trial evidence) add objects on the same key.

## 3. The four decisions that mattered

1. **Identity once, in clean.** One table, `drug_xref`, maps every distinct drug name string to an `rxcui`, and every source joins through it. A row added to the override file fixes every downstream table on the next run; 99.61% of formulary drug mentions resolve ([S2](results/S2.md)).
2. **Incremental where it is expensive, full where it is cheap.** FAERS loads only new quarters, labels only new versions, and recalls only new reports plus a re-check of those still open. Counts and signals are rebuilt from clean each time, which is fast and always correct. A daily run takes 94 to 108 s ([C3](results/C3.md)).
3. **The text step is keyed by label version and extractor version.** A new FAERS quarter never re-reads a label: it only re-joins the stored `LabeledReaction` rows to the new signals. A rule change gives a new extractor version and re-runs extraction alone.
4. **Serving is separate from Spark.** Publish copies the formulary's result tables into a small relational database (H2 here, PostgreSQL in Docker). The app has no Spark dependency and stays readable during a rebuild; 100% of 4,800 measured requests finished under one second ([A5](results/A5.md)).

## 4. What we chose not to do

- **No LLM decides.** A rule-based reader matches a reaction dictionary with negation rules and stores the passage and offsets, so every result can be checked. An AI second reader was added after the course as a pipeline stage, off by default for paid calls. It only raises doubts: a pharmacist answers them, and no signal changes ([E11](results/E11.md)).
- **No streaming.** The fastest source changes daily.
- **No user accounts** in the course version. Sign-in and roles were added after the course, and decisions are stored under the signed-in name ([hospital edition](hospital-edition.md)).
- **No case-level rows in results.** The app never shows a single report, and aggregates keep serving small.
- **No PubMed case reports.** Out of scope for the course.
