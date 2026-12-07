# Data issues

Problems we expect in the data, what we do about each, and what we leave. The "Measured" column is filled in from the real data (task S6).

| # | Issue | Handling | Status | Measured |
|---|---|---|---|---|
| 1 | FAERS cases are re-sent as new versions | Keep the highest `caseversion` per `caseid` | Handled | |
| 2 | FAERS cases are later deleted by the FDA | Apply the deleted-case lists | Handled | |
| 3 | Malformed lines in some quarterly files | Reject with reason and count | Handled | |
| 4 | FAERS header columns differ between years | Columns found by header name (TableParser) | Handled | |
| 5 | Free-text drug names: brands, doses, misspellings | Layered resolver and override file; unmatched rate reported | Handled, residue reported | |
| 6 | Combination products | Map to each ingredient | Handled | |
| 7 | Partial dates (year only, year and month) | Parse to the earliest quarter consistent with the value; flag | Handled | |
| 8 | One ingredient has many labels (one per manufacturer) | One reference label per ingredient: single-ingredient labels only, the most recent brand, then the lowest `setId` | Handled; differences between generic labels left | 146 of 152 formulary ingredients (96.1%) have more than one label `setId`; median 10 sets per ingredient (range 1 to 24, counting combination labels that carry the ingredient); 2 of 152 have no reference label (aspirin, sulfamethoxazole; see row 18). `docs/results/S4.md` and query 8 |
| 9 | Labels paraphrase reactions | Synonym file; recall measured on the checked set | Partly handled | pending L7 (criterion 5) |
| 10 | Negated mentions in labels | Negation rules | Handled, accuracy measured | pending L7 (criterion 5) |
| 11 | Reaction is the reason for treatment | Flag from the indications table; shown, not removed | Flagged | |
| 12 | Reports surge after news or an FDA warning | Spike flag; not corrected | Flagged | |
| 13 | Recall records lack structured drug identifiers | Product text through the resolver; unresolved recalls listed separately | Handled, residue shown | 8,846 of 18,201 recalls (48.6%) have no `rxcui`. `docs/results/S5.md` |
| 14 | Reports are not proof of cause | Stated on every signal | Left, by nature of the data | |
| 15 | No count of patients exposed | Medicare Part D claims as a proxy (phase 6) | Left until phase 6 | |
| 16 | Reaction vocabulary changes between MedDRA versions | Terms used as reported; no remapping | Left | |
| 17 | A label names its ingredient in a form the resolver does not map (`INFLIXIMAB, LICENSE HOLDER UNSPECIFIED`) | The version is rejected with reason `label ingredient unresolved`; other versions of the same sets still resolve, so the reference choice is unchanged | Handled; an override row is proposed to S2 | 10 of 11,483 label versions (0.09%), all infliximab. `docs/results/S4.md` |
| 18 | Some formulary ingredients have only combination labels | A combination label is never the reference; their signals show "no reference label" | Left | 2 of 152 formulary ingredients: aspirin (35 versions in 10 sets), sulfamethoxazole (75 versions in 10 sets, all with trimethoprim). `docs/results/S4.md` |
| 19 | A recall carries one `rxcui` although the product can be a combination | The first product-text candidate that resolves gives the `rxcui`; the other ingredients get no recall | Left | At least 279 of 18,201 recalls (1.5%) name two or more formulary ingredients in their product text (query 19; a lower bound, since abbreviations such as HCTZ are not counted) |
| 20 | Ready-to-use admixtures ("fentaNYL in 0.9% sodium chloride") defeat the product-text rules | Left unresolved | Left; a rule that also cuts at " in " is proposed | 218 of 8,846 unresolved recalls (2.5%). `docs/results/S5.md` |
| 21 | Unresolved recalls that carry openFDA's own `openfda.rxcui` | Not used: the values are product-level identifiers, not ingredients | Left; mapping them through `raw.rxnorm_ingredient_map` is the lead's decision | 741 of 18,201 recalls (4.1%); resolving them would raise the resolution rate from 51.4% to at most 55.5%. `docs/results/S5.md` |
| 22 | A recall could appear more than once in raw although `recall_raw` is upserted by `recall_number` | `clean.recall` keeps the latest row per `recallNumber` | Handled | 0 of 18,201 recalls appear twice. `docs/results/S5.md` |

New issues found during the build are added here with their size.
