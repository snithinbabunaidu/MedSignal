# Architecture

## Data flow

```mermaid
flowchart LR
  subgraph Sources
    F[FAERS<br/>$-delimited, quarterly]
    R[RxNorm<br/>pipe-delimited, monthly]
    D[DailyMed labels<br/>SPL XML, daily]
    E[openFDA recalls<br/>JSON, weekly]
    W[FDA warnings<br/>curated CSV]
  end
  subgraph Parse
    TP[TableParser 1.7<br/>in Spark, Scala 2.13]
    XD[XmlDoc 1.2<br/>labels module, Scala 3]
    SJ[Spark JSON reader]
  end
  F --> TP
  R --> TP
  W --> TP
  D --> XD
  E --> SJ
  TP --> B[(Raw<br/>as received)]
  XD -->|JSON Lines + schema| B
  SJ --> B
  B --> S[(Clean<br/>deduplicated, one drug ID)]
  S --> G[(Results<br/>ontology)]
  G -->|publish| DB[(Serving DB)]
  DB --> API[http4s API]
  API --> UI[Web pages]
  API -.->|triage events, next run| G
```

All raw, clean and result tables are Delta Lake tables. On a laptop they sit on local disk; the same paths work on object storage.

## Layers

| Layer | Holds | Rules |
|---|---|---|
| Raw | Each source as received, typed, partitioned by arrival unit (FAERS quarter, label version) | Append only. Nothing is fixed here. Rows that fail to parse go to `rejects` with file, line and reason |
| Clean | Deduplicated cases, resolved drug IDs, normalized labels and recalls | One row per real-world thing. Drug identity is resolved here and nowhere else |
| Results | The ontology: objects the application and analyses read | One case class per table. Primary keys unique. Links by `rxcui` |
| Serving | Formulary-scoped copies of result tables in a relational database | Written only by the publish job and the triage endpoint |

## Modules

| Module | Scala | Depends on | Notes |
|---|---|---|---|
| `labels` | 3.9 | xmldoc-core, xmldoc-json, circe | Command line tool: label XML in, JSON Lines and schema string out |
| `pipeline` | 2.13 | spark-sql 4.0.x (provided), delta-spark, tableparser-core and tableparser-spark 1.7.2, graphframes, spark-mllib | All Spark jobs |
| `app` | 3.9 | http4s, circe, a JDBC library | Reads the serving database only |

Why three: Spark is published for Scala 2.13 only; XmlDoc needs Scala 3.9; TableParser's Spark support is on its 1.x line for Scala 2.13. The modules never depend on each other's classes. `labels` hands `pipeline` JSON Lines and a schema string generated from the same case class, so the two cannot drift apart. `pipeline` hands `app` database tables.

JDK 21 everywhere.

### Packages in `pipeline`

| Package | Responsibility |
|---|---|
| `common` | Delta helpers, manifest, metrics, `Reject`, config |
| `raw` | One reader per source |
| `identity` | `drug_xref` resolver |
| `clean` | Deduplication and normalized tables |
| `stats` | Pure statistical functions (no Spark); see [functional-design.md](functional-design.md) |
| `signals` | Counts, 2x2 tables, screen and score |
| `labeltext` | Sentence splitting, dictionary, matcher, negation, evaluator |
| `changes` | Change feed |
| `quality` | Checks |
| `backtest` | As-of rebuild and scoring |
| `advanced` | Class effects, interactions, ranking model |
| `publish` | Export to the serving database |
| `run` | Command line entry points |

## How the professor's libraries are used

**TableParser** parses delimited text into case classes and returns a `Try` per row. It reads FAERS (`$`-delimited, header changes across years), RxNorm (pipe-delimited), Medicare Part D, the formulary, the FDA warning answer key and the checked set. For FAERS the row parser runs inside Spark executors over `spark.read.textFile`, the pattern in `tableparser-spark`'s `DatasetMapper`. A `Failure` becomes a row in `rejects`; this is how "no row silently lost" is enforced.

**XmlDoc** parses label XML. Derived extractors map label sections to case classes; `XmlStream` extracts sections without loading whole documents; `GenericElement` handles irregular body content. Its `json` module writes JSON Lines and derives the Spark schema.

Both uses are confirmed by spikes F4 and F5 before the design is fixed; the fallbacks are in the project plan.

## Decisions that matter most

1. **Identity once, in clean.** A single `drug_xref` table over distinct name strings. A fix to a name mapping fixes every downstream table.
2. **Incremental where it is expensive, full where it is cheap.** Parsing, deduplication, identity and label extraction are incremental. Aggregates over the clean tables are rebuilt, because that is fast and always correct. A test proves both paths give the same result tables.
3. **The text step is keyed by label version and extractor version.** A new FAERS quarter never re-reads a label. A rule change re-runs extraction and nothing else.
4. **Serving is separate from Spark.** The app reads a small database and stays up during a rebuild.

## Cadence

| Run | Trigger | Stages |
|---|---|---|
| Daily | New label versions | Label ingest and extraction for new versions; labeled status; change feed; publish |
| Weekly | Recall updates | Recall merge; change feed; publish |
| Quarterly | New FAERS quarter | FAERS parse and merge; identity for new strings; signals; change feed; publish |
| Full | On demand | Everything from raw files |

FAERS changes only quarterly, so most daily changes are recalls and label updates. The app says so.
