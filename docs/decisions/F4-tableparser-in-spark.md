# F4 decision: which parser reads the bulk FAERS files

Decided 2026-11-30. Spike code: `pipeline/src/main/scala/medsignal/spike/tableparser/`.

## Choice

**TableParser 1.7.2 reads the bulk FAERS files, running inside the Spark executors.** Spark's CSV reader is not used for FAERS.

## Context

FAERS is the largest source: about 49 quarters (2014Q3 to 2026Q3), five data files each, `$`-delimited text with a header row and no quoting. Every line must end up as a typed row or as a reject with its file, line number and reason (acceptance criterion 1). The course asks for the professor's TableParser; the open question was whether it is fast enough for the bulk files and whether it can run inside Spark at all.

## Options

| | Option | How rows and rejects are produced |
|---|---|---|
| A | TableParser row parser inside `mapPartitions` | The parser returns `Try[Row]` per line; a failure carries the reason |
| B | Spark's CSV reader for bulk FAERS, TableParser for the small files | A corrupt-record column marks bad lines; typed checks need extra casts |

## Measurements

Machine: Intel Core i7-13620H (16 logical cores), Windows 11 with WSL2 (Ubuntu 26.04, 15 GB), Temurin JDK 21.0.13, Spark 4.0.5, `local[8]`, 4 GB heap. Each reader was run once to warm up and then three times. The files were already in the page cache, so disk reading is not in these numbers. Run with `sbt "pipeline/runMain medsignal.spike.tableparser.SpikeMain <file> local[8] 3"`.

`DRUG26Q3.txt` (147.3 MB, 1,582,986 data lines):

| Reader | Good rows | Bad rows | Seconds (three runs) | Rows per second (best) |
|---|---|---|---|---|
| (a) TableParser in `mapPartitions` | 1,582,986 | 0 | 4.08, 4.08, 3.67 | 431,000 |
| (b) Spark CSV reader | 1,582,986 | 0 | 0.56, 0.56, 0.54 | 2,947,000 |
| (c) `textFile.count()`, the floor | 1,582,986 | | 0.12, 0.14, 0.12 | 13,717,000 |
| (d) `textFile.rdd.zipWithIndex().count()` | 1,582,986 | | 0.21, 0.22, 0.20 | 7,855,000 |
| (e) TableParser with line numbers | 1,582,986 | 0 | 4.17, 4.04, 3.71 | 427,000 |

`DRUG14Q3.txt` (64.5 MB, 688,140 data lines):

| Reader | Good rows | Bad rows | Seconds (three runs) | Rows per second (best) |
|---|---|---|---|---|
| (a) TableParser in `mapPartitions` | 688,140 | 0 | 1.95, 1.95, 1.76 | 390,000 |
| (b) Spark CSV reader | 688,140 | 0 | 0.40, 0.35, 0.34 | 2,009,000 |
| (c) `textFile.count()`, the floor | 688,140 | | 0.10, 0.10, 0.09 | 8,078,000 |
| (e) TableParser with line numbers | 688,140 | 0 | 1.85, 1.68, 1.86 | 408,000 |

(a) and (b) give the same row counts on both files.

**Extrapolation.** TableParser processed 33 to 40 MB of text per second on 8 cores. The text files of one quarter total 152 MB (2014Q3) and 328 MB (2026Q3); taking the mean, 240 MB, over 49 quarters gives about 11.8 GB, which is about 5.6 minutes at 35 MB per second. Even if every quarter were as large as the latest one (16 GB), it is under 8 minutes. The decision rule in the brief was 15 minutes.

## Why

- **It is fast enough.** About 6 minutes for all of FAERS against a 45-minute budget for the whole rebuild (criterion 3). The CSV reader is about seven times faster, but that saves minutes, not the budget.
- **Rejects are exact.** The parser's `Try` gives one reason per failed line, and the line number comes with it. No second mechanism is needed.
- **Spark's CSV reader miscounts bad lines with its default settings.** With column pruning on (the default), a line with too few fields is not marked corrupt when the columns the query uses are present: on the three-line bad sample it reported 3 good rows and 0 bad instead of 2 and 1. It is only correct with `spark.sql.csv.parser.columnPruning.enabled = false`. This is a silent error in exactly the number criterion 1 reports. A test in the spike records it.
- **One parser for every delimited source.** FAERS, RxNorm, Part D and the reference CSVs all go through the same library.

## Answers to the brief's questions

| Question | Answer |
|---|---|
| Serialization | A parser built on the driver cannot be shipped: Spark fails with `NotSerializableException`, because TableParser's `LineParser` is not serializable. Building the parser inside `mapPartitions`, once per partition, works. A test covers both. |
| Encoder | `Either` and `Try` have no Spark encoder. A case class with two options works: `Parsed(row: Option[DrugRow], error: Option[String])`. Spark encodes it, and good and bad rows are counted in one pass. |
| Header by name | The DRUG header is identical in 2014Q3 and 2026Q3 (20 columns). The parser finds columns by name, and a test with the columns in a different order passes. |
| Line numbers | `spark.read.textFile(path).rdd.zipWithIndex()` follows file order, including across partitions (tested with 512-byte partitions). The header is index 0, so the line number is index + 1. Cost: none measurable on the whole parse (compare (a) and (e)); the extra pass it needs is 0.2 seconds. |
| Bad lines | None. Both DRUG files have exactly 20 fields on every line and every `primaryid`, `caseid` and `drug_seq` is a number, so there are no failure messages to rank. Lines broken by an embedded line break (data-issues.md, issue 3) did not occur in these two files. |
| Encoding | 2026Q3 is pure ASCII. 2014Q3 has 10 lines with non-ASCII bytes, all valid UTF-8 (the characters are a degree sign and the fractions one quarter and three quarters, inside dose text). `textFile` reads UTF-8, so they are read correctly. |
| Line endings | Both files end lines with CR LF. Spark's text reader removes both characters. A plain Java or Scala reader that splits on LF leaves the CR on the last field, so the parser removes a trailing CR itself. |
| The library's `DatasetMapper` | Not used. It replaces every failed line with a caller-supplied "missing" value and prints the message to standard error, so a reject cannot be recorded. The `mapPartitions` form is as short and keeps the failure. |

## Consequences for I2

**Code pattern** (working code: `DrugParsing.withLineNumbers` in `SpikeMain.scala`):

```scala
val indexed = spark.read.textFile(path).rdd.zipWithIndex()
val header  = indexed.first()._1
indexed.filter { case (_, index) => index > 0 }.mapPartitions { it =>
  val parse = parser(header)                     // built on the executor, once per partition
  it.map { case (line, index) =>
    val parsed = Parsed.from(parse(line))
    NumberedParsed(index + 1, line, parsed.row, parsed.error)   // line 1 is the header
  }
}.toDS()
```

**What a line parser must do** (working code: `TableParserDrugParser.scala`):

1. **Row configuration.** TableParser always tries a quoted cell and a list cell before a plain one. FAERS has no quoting, and drug names contain double quotes, braces, bars and commas. Set the delimiter to `\$`, the plain-cell pattern to `[^$]*`, and the quote, list separator and list brackets to control characters that never occur (`\u0000` to `\u0003`). Tests cover a quote, braces, a bar and a comma inside a name.
2. **Check the field count.** Split the line with `LineParser`, compare the number of cells with the header, then convert with `StandardStringsParser[T]`. Without this check a truncated line still parses whenever the columns the case class reads are present. The reason text is `expected 20 fields, found 3`.
3. **Optional text.** Use `cellParserOptionNonEmptyString` as the `CellParser[Option[String]]`, so an empty cell is `None`. The default option parser gives `Some("")`.
4. **Field names.** Name the case class fields exactly as the header columns (`drug_seq`, `role_cod`), as contracts.md already does. No column helper is then needed.
5. **At most 13 fields per case class.** TableParser provides `cellParser1` to `cellParser13`. A table that needs more typed fields must group them into nested case classes. Check each FAERS table in contracts.md against this before writing its parser.
6. **Remove a trailing CR** from the header and from each line.

**The wrapper type.** `Parsed(row: Option[T], error: Option[String])` per table, or one generic `NumberedParsed[T]`; the spike used concrete types. A reject is built from the wrapper: `file` and `line` from the pattern above, `raw` is the line, `reason` is `error`.

**Accounting.** Lines in equals rows plus rejects by construction: each line becomes exactly one wrapper with either `row` or `error` set.

## Consequences outside I2

- **`sbt run` now starts in the repository root.** A forked `runMain` started in `pipeline/`, so the relative data folder resolved to `pipeline/data`. `build.sbt` now sets `run / baseDirectory` to the root for all modules. F3's guide can rely on `data/` being at the root.
- **Anyone who uses Spark's CSV reader for another source** must turn column pruning off before counting corrupt records, or read every column.
- **No change to contracts.md is needed.** Decision 8 already says the wrapper type is defined here.

## Open issues

- Only the DRUG file was measured, on two quarters. The other four tables and the other 47 quarters are first parsed by I2, which reports rejects by reason.
- The timings exclude writing Delta tables and exclude disk reads.
- Running under `spark-submit` with the Scala library that Spark ships (2.13.16, while TableParser was built with 2.13.18) is untested here. A6 must confirm it.
- TableParser logs one INFO line each time a `LineParser` is built, which is once per partition. Harmless, but visible in run logs.
