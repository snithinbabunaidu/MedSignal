# Checked labels: annotation guidelines

How to annotate the checked set (task L6). Each label is read by a person. Never pre-fill a file from the extractor's output, and never annotate with an automatic tool: the key must stay independent of what it scores.

## What to read

- Read only two sections: `34084-4` (adverse reactions) and `34066-1` (boxed warning). The text is in `data/raw/checked_export/<setId>_v<version>_<loinc>.txt`.
- `sectionsAnnotated` lists the sections the label actually has. A label without a boxed warning lists only `34084-4`.
- Read the version named in `selection.csv` and no other.

## Rules

1. Record a reaction when the section states or lists it as an adverse reaction of this drug. It may appear in prose, a list or a table, at any frequency.
2. Write it as its FAERS term. Look it up in `data/raw/checked_export/faers_terms.txt` and mind British spelling (`DIARRHOEA`, `HYPOGLYCAEMIA`). If the label words it another way ("low blood sugar"), record the term. If no FAERS term exists, do not record it; add the wording to the "no term" list in `docs/results/L6.md`.
3. Write one object per term and section, however many times it is mentioned.
4. Set `negated = true` when the section mentions the reaction only to say it did not occur ("No cases of pancreatitis were observed"). If the section has both a negated and a plain mention, set `negated = false`.
5. Do not record:
   - reactions listed only for a comparator or placebo, with an explicit statement that the drug did not differ;
   - conditions that are the reason for treatment;
   - laboratory names without a direction.
6. Use the most specific term the text supports, and do not add broader terms as well.
7. When unsure, decide, then add the case and the decision under "Hard cases" below so the other annotator decides the same way.

## File format

Name the file `<setId>_v<version>.json`. For a shared label, name it `shared/<setId>_v<version>_<annotator>.json`. The schema is:

```json
{
  "setId": "...",
  "version": 14,
  "annotator": "A",
  "sectionsAnnotated": ["34066-1", "34084-4"],
  "reactions": [
    { "term": "PANCREATITIS", "loinc": "34084-4", "negated": true }
  ]
}
```

- All five fields are required, and no others are allowed.
- `annotator` is `A` or `B`.
- Each `reactions[].loinc` must be in `sectionsAnnotated`.
- No (`term`, `loinc`) pair may appear twice in a file.
- Annotate the shared labels without looking at the other annotator's files.
- Commit only files with your own annotator letter.

## Hard cases

None yet. Add each one as: label (setId, version), the wording, the decision, and who decided.
