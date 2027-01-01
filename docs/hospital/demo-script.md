# Hospital demo, 12 minutes

The recalls are real FDA data. The hospital, its people and its purchases are made up: say so aloud. This script was walked through in the app on 2027-01-01; the home page has changed since, and the first step was updated from the code, not walked through again. Recalls change, so rehearse on the day.

## Before the meeting

Start it on your own computer (Java 21, sbt, Python 3 and an internet connection; no Docker):

    scripts/hospital/demo/start.sh --fresh

It builds the app, loads the FDA's recalls, fills in the demo hospital and prints the address and where the three accounts are written. Allow ten minutes the first time. Without `--fresh` it goes on with what was there.

- Sign in as the **pharmacist** in one window, and as the **viewer** (the nurse) in a phone-sized window or a second browser.
- For a phone in the room, the app must be reached over HTTPS ([install.md](install.md#https)); the camera does not work without it. Typing the code always works.
- Take screenshots of every scene, in case the network fails.
- Never demo on a hospital's real data.

| To show | Scan or type on "Check a package" | Answer |
|---|---|---|
| A recalled vial | `(01)00355150471102(17)280731(10)3VM26026A` | Affected, D-0200-2027, Class I |
| A product recalled for one lot, another lot in hand | `(01)00351991817017(17)280228(10)PK25110099` (propranolol) | No match found |
| The vancomycin barcode without a lot | `(01)00355150471102` | Cannot tell |
| Vancomycin, a lot the recall does not name | `(01)00355150471102(17)280930(10)3VM26031A` | Cannot tell: the new recall does not name it, but old recalls of compounded vancomycin give no drug code |

Opening (30 s): "One question: does this recall affect us? Answered in minutes, with proof."

## 1. 7 am, urgent recall (2.5 min)

- **Say:** "It is seven in the morning. A Class I recall came in overnight: glass in vancomycin."
- **Click:** Home (the page is headed "This morning"). Under "Active recalls", **Open case** on D-0200-2027. The section above it, about signals, says it cannot be answered: this demo loads none.
- **Point out:** the FDA's own sentence with the lot marked. Two purchases of the same vial: one is the recalled lot, one is "Lot not named".
- **Click:** under Steps, record the assessment "Affects us".

## 2. Units are asked, a nurse answers (3 min)

- **Click:** **Ask 6 units to pull**.
- **As the nurse, phone-sized:** Pulls, choose "Intensive care", type 3, **Removed this quantity**, **Record**.
- **Back as the pharmacist:** "1 of 6 units confirmed, 5 waiting."
- **Say:** "The open ones are the point. You see who has not looked yet."
- **Point out:** a count of 0 is also an answer. A wrong count is withdrawn, never erased.

## 3. Somebody holds a vial (2 min)

- **Say:** "A nurse finds one more vial in a drawer."
- **Click:** Check a package, and the first three codes above. Use the fourth if someone asks why it does not just say yes or no.
- **Point out:** the three answers. "No match found" carries its date and is not a statement that the product is safe; the app never says so.

## 4. Recalled, so what now? (1.5 min)

- **Click:** on the case, **Alternatives**. Then Shortages.
- **Say:** "Pulling it is half the job; patients still need the drug. This is a list to review, not a substitution order. A pharmacist decides."

## 5. Surveyor and committee (2.5 min)

- **Click:** on the case, record staff notified, returned with a return number, then **Close the case**. Confirm the other units first if there is time.
- **Click:** **Printable record**. Then Reports, the monthly packet.
- **Say:** "Who was told, what they found, when. One document instead of binders and e-mail." Do not claim it satisfies any accreditation standard; ask what their surveyor asks for.

Close: "We propose a side-by-side pilot. Your current process stays in charge." Leave [pilot-plan.md](pilot-plan.md).

## Hard questions

**How is this different from the paid recall service we have?**
It is narrower. It reads public FDA data. Commercial services may also collect manufacturer and wholesaler notices, cover devices and supplies, verify matches with staff, connect to inventory systems and offer contracts and support; ask your vendor which. This tool is self-hosted, the matching rules are readable, and your records stay with you. Do not promise it replaces the service. The pilot measures the gap.

**Can it miss a recall?**
Yes. FDA's enforcement reports are published after a firm starts a recall, sometimes weeks later; early notices on fda.gov help but do not cover all recalls. Some notices name no NDC or write lots as free text. Letters sent only to customers are not seen. A scan can be misread. That is why there is "cannot tell", never "safe", and why current processes continue.

**Is it validated? Is it a medical device?**
Not validated. No regulatory assessment has been made. The pilot includes a pharmacist validation checklist; your quality and legal teams decide on use.

**Who may use the adverse reaction terms?**
The signal pages use FDA adverse event reports coded in MedDRA, which is licensed by its maintenance organisation (MSSO). The hospital edition does not load them, and the pages appear only when signals are published. Before using or sharing signal data, check what licence your organisation holds.

**Where does our data go?**
Your records stay on your server. The app asks FDA for recalls and shortages, and calls no AI. The AI label reader is part of the data pipeline, which this install does not run; where it is turned on, it sends only public label text. See [security.md](security.md#what-leaves-the-building).

**Who supports it at 2 am?**
No one, today. It is a student-built project with no support agreement. Downtime is covered by your paper procedure ([operations.md](operations.md#downtime-procedure-keep-a-printed-copy-in-the-pharmacy)).

**Is it free and open source?**
Not yet a settled answer: there is no licence file in the repository.

**Does it work with our EHR, wholesaler or cabinets? Single sign-on?**
No. Purchases come in as files, and accounts are local.
