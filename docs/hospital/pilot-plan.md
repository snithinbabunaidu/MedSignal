# Pilot plan

10 weeks, allowed to run between 8 and 12. MedSignal runs **beside** the current recall process, which stays the process of record. No decision rests on MedSignal alone.

## People

A pharmacist lead, one technician, one or two nursing units, an IT contact, someone from quality or risk.

## Weeks

| Weeks | Work |
|---|---|
| 0 (before) | Licence agreed, IT and security review, install, HTTPS, backup and restore drill, accounts |
| 1-2 | Validation checklist below; load formulary and purchase files; train |
| 3-8 | Both processes for every recall; weekly 30-minute review of differences |
| 9 | Downtime drill, restore drill |
| 10 | Results and decision: stop, extend, or adopt for a stated scope |

## Measures

Record them from week 3, for both processes. Set targets with the hospital before starting.

| Measure | How |
|---|---|
| Recalls that concerned the site, found by each process | Weekly reconciliation; every difference explained |
| **Missed by MedSignal** | Found by the current process, not shown or shown as no match |
| Wrong "affected" | Pharmacist judgement |
| Share answered "cannot tell" | From the checks and recalls |
| Hours from FDA or vendor notice to first seen | Timestamps |
| Minutes from seen to "does it affect us" | Timed |
| Hours until all units confirmed | Pull records |
| Scans that failed to read | Tally |
| Feed or app downtime | Logs |
| Staff view | Short survey at weeks 4 and 10 |

## Stop rules

Stop, and tell the hospital's quality lead, if any of these happens:

- A Class I recall for a stocked product is shown as **no match**.
- A record of what someone did is lost or changed, or a restore drill fails.
- Patient information is found in the system.
- A security problem that cannot be fixed quickly.
- Staff start relying on MedSignal instead of the current process.

Pause and review if the data is stale for more than 24 hours, or if "cannot tell" is so frequent that staff stop reading it.

## Pharmacist validation checklist

Use past recalls with known answers. Record expected and actual for each, the date, the app version (`git log -1 --oneline`) and who checked.

- [ ] Stocked product, recalled lot: **affected**
- [ ] Same product, lot not in the recall: not shown as affected, and the wording does not call it safe
- [ ] Recall covering all lots: **affected**
- [ ] Recall giving a lot range or free-text lots: **affected** or **cannot tell**, never no match
- [ ] Recall naming no NDC: still visible to the pharmacist
- [ ] Same NDC written 4-4-2, 5-3-2, 5-4-1 and as 11 digits: same answer
- [ ] Barcodes from at least 30 packages on your shelves, including vials and unit doses
- [ ] Unreadable or wrong barcode: a clear message, no answer guessed
- [ ] A Class I recall raises an alert with a due time
- [ ] A viewer cannot do pharmacist or admin actions
- [ ] A confirmation cannot be edited or deleted; a correction appears as a new row
- [ ] The recall report agrees with what was done
- [ ] Network to FDA cut: staleness is visible
- [ ] Restore drill passes

Signed: ______________  Date: ______________
