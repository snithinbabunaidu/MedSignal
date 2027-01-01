# Ontology (result layer)

Each object is one Delta table and one Scala case class. Every object links to `Drug` by `rxcui`, the RxNorm ingredient identifier.

```mermaid
erDiagram
  Drug ||--o{ Label : has
  Label ||--o{ LabeledReaction : lists
  Label ||--o{ AiFinding : "read by the AI"
  Drug ||--o{ AdverseEventStat : "reported with"
  Drug ||--o{ Signal : shows
  Signal }o--o| LabeledReaction : "decided by"
  Signal ||--o{ TriageDecision : "triaged by"
  Drug ||--o{ Recall : "subject of"
  Drug ||--o{ ChangeEvent : about
```

## Objects

| Object | Primary key | Fields | Built from |
|---|---|---|---|
| `Drug` | `rxcui` | ingredient name, drug class, on-formulary flag | RxNorm, RxClass, formulary |
| `Label` | `setId`, `version` | `rxcui`, effective date, reference-label flag, section texts | clean `label_version` |
| `LabeledReaction` | `setId`, `version`, `term`, `extractorVersion` | section code, passage, start and end offsets, negated flag | label extraction |
| `AdverseEventStat` | `rxcui`, `term`, `quarter` | case count, serious count, death count, cumulative count | clean case tables |
| `Signal` | `rxcui`, `term` | a, b, c, d counts; PRR; chi-square; odds ratio with 95% interval; score and its components; first-flagged quarter; indication flag; spike flag; labeled status and the deciding `LabeledReaction`; triage status | `AdverseEventStat`, `LabeledReaction`, `TriageDecision` |
| `Recall` | `recallNumber` | `rxcui` (nullable), classification, reason, status, initiation and report dates, product text, source URL | clean `recall` |
| `ChangeEvent` | `runDate`, `kind`, `objectKey` | kind (new signal, signal labeled, label updated, recall opened, recall closed), before and after values | diff of two runs |
| `TriageDecision` | `eventId` | signal key, decision (review, escalate, dismiss), note, user, timestamp | the app; append only |
| `AiFinding` | `setId`, `version`, `loinc`, `term` | negated flag, quoted passage and offsets, model, effort, prompt version, read time | the AI reader (`labeltext.second_read`) |

An `AiFinding` never changes a `Signal` or a `LabeledReaction`. A pharmacist's answer to one (on the label, or not) is kept by the app in `ai_review_event`, which only grows.

`AdverseEventStat` is the aggregate form of adverse event reports. Case-level rows stay in clean (`case`, `case_drug`, `case_reaction`) because the application never needs a single report, and aggregates keep the result layer small.

Objects added in phase 6: `SignalHistory` (signal as of each quarter), `BacktestResult`, `ClassSignal`, `InteractionSignal`, `TrialEvidence`, `Exposure`.

## Operational tables

| Table | Purpose |
|---|---|
| `run_manifest` | Per source: files or versions loaded, checksums, watermark |
| `run_metrics` | Per job run: rows in, out, rejected; duration; newest source date; check results |
| `rejects` | Every input row that failed to parse or validate, with file, line and reason |
| `extraction_score` | Checked-set precision, recall and negation accuracy per extractor version |
| `ai_section_read` | Per label section: read, failed or unread by the AI reader, with the reason and cost |
| `ai_score` | The AI reader's precision and recall on each checked set |

## Extending it

To add a source:

1. Add a raw reader and case class.
2. Map its drug names through `drug_xref` in clean.
3. Add one results object keyed by `rxcui`.
4. Add it to the publish job if the app needs it.

Nothing existing changes.
