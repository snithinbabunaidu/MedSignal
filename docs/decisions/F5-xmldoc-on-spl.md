# F5 decision: how XmlDoc reads DailyMed labels

Decided 2026-12-03. Spike code: `labels/src/main/scala/medsignal/spike/`. XmlDoc 1.2.2, Scala 3.9.0.

## Choice

**Derived extractors read the structure of a label; `GenericElement` holds everything with mixed content, and our own `plainText` walks it.** The whole document is read at once; `XmlStream` is used only to select product data, whose depth varies.

## Context

I5 turns each label into `LabelSection` records. The open questions were the HL7 namespace, sections nested to any depth, and text that mixes words with markup.

Five real labels, downloaded from `https://dailymed.nlm.nih.gov/dailymed/services/v2/spls/{setid}.xml` on 2026-12-03, are in `labels/src/test/resources/F5/`:

| Fixture | Label | setId | Version | Size | Chosen for |
|---|---|---|---|---|---|
| `brand_boxed.xml` | Singulair | 482dcc92-b47f-4ea6-854a-f5ac2aea7842 | 6 | 238 KB | Brand, boxed warning |
| `generic.xml` | Zolpidem tartrate (Major) | d34336b1-7041-4078-beda-94bc9d9f771e | 20 | 176 KB | Generic (ANDA) |
| `old_format.xml` | Theophylline ER (Teva) | 25eabefa-518b-4030-9b72-01ac8b3deba9 | 4 | 234 KB | No 43685-7 |
| `combination.xml` | Janumet XR | 64beb3d2-3aeb-4cd5-ba11-dacf6c9a5b50 | 44 | 419 KB | Two active ingredients |
| `tables.xml` | Neurontin | 97935fd9-1d4a-43b6-a5d9-de994591187b | 49 | 334 KB | Tables in adverse reactions |

Four more were looked at but not kept: zolpidem capsules (Almatica, NDA), sitagliptin and metformin (Dr. Reddy's), hydroxyzine pamoate (Teva, old format) and levofloxacin (A-S Medication).

## What was tried

| Attempt | Result |
|---|---|
| `title: String`, `text: String` | **Fails** on mixed content: `text` as a `String` read 1 of 52 sections in Singulair and 2 of 25 in theophylline. The failure is explicit, not a wrong value |
| `title: GenericElement`, `maybeText: Option[GenericElement]` | Works |
| Recursive `Section` with `component: Seq[SectionComponent]` | Works: in all five labels it finds exactly the sections the XML has, in document order |
| The same with a plural field, `Components: Seq[...]` | **Fails** on every section: a plural field with no matching child is an error, so leaf sections cannot be read |
| Required fields, `setId: IdRoot` | Reads, but see "Required fields search at any depth" |
| `name: Name($: String)` for product names | **Fails** on Janumet XR: `<name>JANUMET <suffix>XR</suffix></name>` |
| `XmlStream` selector `section` | Gives outermost sections only; a selected element is not searched again |

## What worked

```scala
final case class IdRoot(_root: String) derives Extractor
final case class IntValue(_value: Int) derives Extractor
final case class TextValue(_value: String) derives Extractor
final case class Code(_code: String) derives Extractor

final case class Section(
    maybeCode: Option[Code],
    maybeTitle: Option[GenericElement],
    maybeText: Option[GenericElement],
    component: Seq[SectionComponent]
)
object Section:
  given Extractor[Section] = Extractor.derived // a given, because the type is recursive

final case class SectionComponent(maybeSection: Option[Section]) derives Extractor
final case class StructuredBody(component: Seq[SectionComponent]) derives Extractor
final case class BodyComponent(structuredBody: StructuredBody) derives Extractor

final case class SplDocument(
    maybeSetId: Option[IdRoot],
    maybeVersionNumber: Option[IntValue],
    maybeEffectiveTime: Option[TextValue],
    maybeTitle: Option[GenericElement],
    component: BodyComponent
) derives Extractor

// product data, selected with XmlStream: "ingredient", "approval", "manufacturedProduct/manufacturedProduct"
final case class IngredientSubstance(maybeName: Option[GenericElement]) derives Extractor
final case class Ingredient(_classCode: String, maybeIngredientSubstance: Option[IngredientSubstance]) derives Extractor
final case class Approval(maybeCode: Option[Code]) derives Extractor
final case class GenericMedicine(maybeName: Option[GenericElement]) derives Extractor
final case class EntityWithGeneric(maybeGenericMedicine: Option[GenericMedicine]) derives Extractor
final case class Product(maybeName: Option[GenericElement], maybeAsEntityWithGeneric: Option[EntityWithGeneric]) derives Extractor
```

`Extractor.extract[SplDocument](XML.loadFile(f))` returns a `Try`; wrap `loadFile` in `Try` as well, because malformed XML is thrown.

## Answers to the brief's questions

| Question | Answer |
|---|---|
| Attributes | `_root` and `_value` read the attributes `root` and `value` |
| Namespaces | Tags are matched by local name, so the default namespace needs no handling. In a `GenericElement` the tag is unprefixed and the declaration appears as an `xmlns` attribute, which `plainText` ignores |
| Nested sections | Recursive derivation works. A section's own `text` does not include its subsections, so the parent's text is built as own text, then each subsection's title and text |
| Tables and lists | No typed model; `plainText` puts each row and item on a line and one space between cells |
| Can derived extractors do mixed content? | No. `GenericElement` is needed for every `title`, `text` and `name` |
| `XmlStream` for whole labels? | Not worth it for sections; see below |

**Required fields search at any depth.** When a required field has no matching child, XmlDoc retries with `\\` (any depth). A document without its own `setId` would silently take the one in `relatedDocument`. An optional field (`maybeSetId`) looks at direct children only. So every field whose absence must be noticed is a `maybe` field, checked afterwards. A test shows both behaviors.

**Excerpts.** A section can hold an `excerpt` with the highlights copy of its content (7 to 10 per PLR label here). The model does not read `excerpt`, so the copy never reaches the text.

## Fallback for mixed content

`SplSpike.plainText(e: GenericElement)`:

- walks in document order and keeps text and CDATA; line breaks in the file count as spaces;
- `paragraph`, `list`, `item`, `table`, `tr`, `caption`, `br`, `title`, `text` and `footnote` start and end a line;
- a table cell is joined to its neighbours by one space, and line breaks inside it become spaces;
- runs of whitespace, including non-breaking spaces, become one space; empty lines are dropped.

**No space is added around inline elements.** The brief suggested one between inline pieces, but real labels break words at them (`in <content>vitr</content>o` in the Dr. Reddy's label), and no pair of adjacent `content` elements joined two words in the five first-choice labels.

## Streaming against the whole document

Best of 20 runs after 20 warm-up runs, reading all sections (Oracle JDK 21.0.8, macOS).

| Label | Whole document | `XmlStream("section")` |
|---|---|---|
| Singulair, 238 KB | 28.9 MB allocated, 7.9 ms | 16.8 MB, 5.6 ms |
| Janumet XR, 419 KB | 83.4 MB, 14.4 ms | 56.0 MB, 8.9 ms |
| Zolpidem, 176 KB | 22.7 MB, 3.7 ms | 13.9 MB, 2.5 ms |

Streaming allocates 33 to 46% less over the five labels and saves at most 6 ms a label. It does not return the metadata, which needs another pass. I5 should read the whole document. These are allocations over a run, not peak memory.

## Findings on LOINC codes

Number of sections with each code, at any depth:

| Label | 34066-1 | 43685-7 | 34084-4 | 34073-7 | 34071-1 | 42232-9 |
|---|---|---|---|---|---|---|
| Singulair | 1 | 1 | 1 | 1 | 0 | 0 |
| Zolpidem | 1 | 1 | 1 | 1 | 0 | 0 |
| Janumet XR | 1 | 1 | 1 | 2 | 0 | 0 |
| Neurontin | 0 | 1 | 1 | 2 | 0 | 0 |
| Theophylline (old) | 0 | 0 | 1 | 1 | 1 | 4 |

- The four codes are confirmed. A missing 34066-1 is normal: not every drug has a boxed warning.
- **The old-format belief is confirmed** on two labels (theophylline and hydroxyzine): warnings are under 34071-1 and 42232-9, with no 43685-7. Decisions 14 and 31 in contracts.md stand, and I5 extracts all six codes.
- No other code in the five labels has "warning" in its section title. A subsection such as 5.1 is usually 42229-5 (unclassified), so it is reached only through its parent.
- **Wanted sections nest.** In theophylline three of the four 42232-9 sections, and the 34073-7 section, are inside the first 42232-9. In Janumet XR an untitled 34073-7 is inside 5.1, and in Neurontin one is inside 12.3 Pharmacokinetics.

## Findings on `isBrand`

Marketing category is `approval/code/@code`: NDA is C73594 and ANDA is C73584. **NDA alone is not enough:** Almatica's zolpidem capsules are an NDA sold as "zolpidem tartrate". The rule the data supports:

> `isBrand` is true when a marketing category is NDA or BLA (C73585) and some product's name differs, ignoring case, from its generic name.

It is right for all five fixtures and the three extra labels it was run on. BLA (C73585) and authorized generics (C73605, excluded by the rule) were not seen in a downloaded label.

Active ingredients are the `ingredient` elements whose `classCode` starts with `ACTI` (ACTIB, ACTIM and ACTIR all occur). They repeat per strength, so take distinct names. Names are salts (`SITAGLIPTIN PHOSPHATE`) and their case varies between labels.

## JSON and schema

`JsonLines.line` (text shortened here):

```json
{"setId":"482dcc92-b47f-4ea6-854a-f5ac2aea7842","version":6,"effectiveDate":"20261019","title":"These highlights do not include all the information needed to use SINGULAIR safely and effectively. See full prescribing information for SINGULAIR.\nSINGULAIR® (montelukast sodium) tablets, for oral use\nSINGULAIR® (montelukast sodium) chewable tablets, for oral use\nSINGULAIR® (montelukast sodium) oral granules\nInitial U.S. Approval: 1998","activeIngredients":["MONTELUKAST SODIUM"],"isBrand":true,"loinc":"34066-1","sectionTitle":"WARNING: SERIOUS NEUROPSYCHIATRIC EVENTS","text":"Serious neuropsychiatric (NP) events have been reported with the use of SINGULAIR. The types of events reported were hig"}
```

`SparkSchema.ddl[LabelSection]`:

```
`setId` STRING, `version` INT, `effectiveDate` STRING, `title` STRING, `activeIngredients` ARRAY<STRING>, `isBrand` BOOLEAN, `loinc` STRING, `sectionTitle` STRING, `text` STRING
```

`Seq[String]` is a JSON array and `ARRAY<STRING>`; `None` is written as `null`, and the schema has no `NOT NULL`.

## Consequences for I5 and I6

1. Use the case classes above with `maybe` fields, and reject on a missing `setId`, `versionNumber` or `effectiveTime`.
2. Extract all six codes. Skip a section inside another wanted section of **the same** code, because the parent's text already contains it. Keep nested sections of a different code. I5's brief says every section gives a record, which would count reactions in theophylline's precautions twice.
3. Use the `isBrand` rule above.
4. `title` contains line breaks; they are escaped in the JSON, so a record stays on one line.
5. I6 needs no change: the generated field names are the contract's, in order.

`LabelSection` and the code list in contracts.md need no change.

## Open issues

- **Bullets.** Some labels write the bullet as `<item><caption>•</caption>...` (126 items in Neurontin, 34 in zolpidem, 4 in Janumet XR). Under I5's rule that `caption` ends a line, the bullet becomes a line of its own. I5 should treat a `caption` inside an `item` as inline.
- **Footnote marks.** A superscript mark stays attached to its word, as does a subscript (`CysLT1`). L3 should expect terms with a trailing mark; not measured here.
- **Stray 34073-7 sections.** Neurontin's nested one is pharmacokinetics, not the drug interactions section. Harmless for adverse reactions; I5 should count how often it happens.
