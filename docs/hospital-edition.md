# Hospital edition: what is built and who owns what

One promise: **does this recall affect us? Answered in minutes, with proof.** A hospital pharmacy runs the app and a
database; no Spark and no FAERS load. The signal pages stay and appear only when signals are published. AI findings
appear with them only when a pipeline has published a reading; the app itself calls no AI.

## Rules for every part

- **Never say "safe".** The three answers are `affected`, `cannot_tell`, `no_match`. `no_match` reads "No match found as of
  <date>", never "safe" or "clear", and never a green tick. Only `impact.Impact` decides an answer; do not write a second rule.
- **No patient data** anywhere: no field asks for it and uploads with other columns are refused.
- **Tables that record what people did only grow.** No UPDATE or DELETE on them; a correction is a new row.
- Names are taken with `Identity.name(request, typed)`; roles are checked in `Auth.protect`, not in routes.
- Times are stored in UTC. The browser may show local time if it says so.
- SQL must run on H2 (PostgreSQL mode) and PostgreSQL 17. `ensureTables` is idempotent.
- Tables of other parts may be missing: use `Database.tablesExist` and degrade, do not fail.
- No new dependency, no file fetched by the browser from another site, no inline script.
- Pages work from 360 px wide, by keyboard, and never show status by colour alone. Use the tokens of `css/app.css`.
- Plain words, short sentences. Say what happened and what to do next.

## Parts

Scala is under `app/src/main/scala/medsignal/api/`, web under `app/src/main/resources/web/`. A part changes only its own files.

| Part | Scala | Web | API |
|---|---|---|---|
| auth | `auth/` | `login.html`, `admin.html`, `js/login.js`, `js/admin.js`, `css/auth.css` | `/api/auth/*`, `/api/users*`, `/api/audit` |
| feed | `feed/` | none | `GET /api/feed`, `POST /api/feed/refresh`, `GET /api/early-notices` |
| scan | `scan/` | `scan.html`, `js/scan*.js`, `css/scan.css` | `GET /api/check`, `GET /api/checks` |
| purchases | `purchases/` | `recalls.html`, `purchases.html`, `js/watched.js`, `js/recalls.js`, `js/purchases.js`, `css/recalls.css` | `/api/purchases*`, `GET /api/impact` |
| alerts | `alerts/` | `alerts.html`, `js/alerts.js`, `css/alerts.css` | `/api/alerts*`, `/api/alert-settings` |
| pulls | `pulls/`, `recall/CaseRoutes`, `recall/Cases` | `case.html`, `js/case*.js`, `pulls.html`, `js/pulls.js`, `css/pulls.css` | `/api/units*`, `/api/pulls*`, `/api/cases*` |
| reports | `reports/` | `reports.html`, `report-recall.html`, `packet.html`, `js/report*.js`, `js/packet.js`, `css/reports.css` | `GET /api/reports/recall/{number}`, `GET /api/reports/packet?month=2026-12` |
| shortages | `shortages/` | `shortages.html`, `js/shortages.js`, `css/shortages.css` | `GET /api/shortages`, `GET /api/alternatives?ndc=&recall=` |
| home | `home/` | `index.html`, `help.html`, `js/common.js`, `js/today.js`, `js/home.js`, `js/help.js`, `css/app.css`, `formulary.html`, `js/formulary.js` | `GET /api/home` |
| ai | `ai/` | `js/ai.js`, `css/ai.css` | `GET /api/ai/drugs/{rxcui}`, `GET /api/ai/signals`, `GET /api/ai/health`, `POST /api/ai/decisions` |
| ops | `Database`, `Main`, `ops/` | none | `GET /api/ready` |

## Shared contracts

**Sign-in.** `GET /api/auth/setup` gives `{needed}`: true until a first admin exists. `POST /api/auth/setup` and
`POST /api/auth/login` take `{username, password, name?}` and set an HttpOnly, SameSite=Strict session cookie.
`GET /api/auth/me` gives `{userId, username, name, role}` or 401. `POST /api/auth/logout` ends the session. Every other
`/api` route answers 401 without a session, except `/api/ready`. HTML, CSS and JS hold no data and are open.

**Roles.** `viewer` reads, checks packages and confirms a pull (`POST /api/pulls/{id}/confirm`). `pharmacist` does all
other work. `admin` also manages users and alert settings. A refusal is 403 with `{error}`.

**common.js** gives `M.me()` (a promise of the signed-in person), sends a 401 to `login.html?next=<page>`, and draws the
header. `M.currentUser()` returns the signed-in name. Pages keep calling `M.header("<page>.html")`.

**Navigation:** Home, Signals (only when signals are published), Recalls, Alerts, Check a package, Pulls, Shortages,
Reports, and under More: Purchases, Formulary, Insights (only when signals are published), Data health, Admin (admins
only), Help.

**Home page** ("This morning"): overdue work first; then "Reported, but not found on the label" with a line on what the
AI found, "Active recalls" and "What changed since yesterday"; then the package check, what else is open and the setup
steps. Each row also names a close reaction the label does state.

**AI review:** `ai_review_event` only grows. A pharmacist answers `confirm` (on the label) or `reject`; no answer changes
a signal.

**Feed tables** (the same as `publish.serving` writes): `recall_notice`, `recall_code`; and `early_notice(link PK, title,
company, product, published_at TIMESTAMP, summary, first_seen_at TIMESTAMP)`. `GET /api/feed` gives `{recalls, open,
latestReportDate, lastSuccessAt, stale, earlyNotices, message}`.

**Check:** `GET /api/check?code=<barcode text or NDC>&lot=&name=` gives `{item, product, answer, findings, asOf, openRecalls,
openWithoutNdc, warnings}`, each finding with its recall. `product` comes from `NdcLookup`.

**Site impact:** `SiteImpact.open` is the only source of "recalls that concern this site". `GET /api/impact` serves it.

**Alerts table:** `alert(alert_id PK, kind, object_key, classification, title, detail, raised_at, due_at, UNIQUE(kind,
object_key))` and `alert_event(event_no, alert_id, step, user_name, note, recorded_at)` with steps `acknowledged`,
`assigned`, `escalated`, `sent`, `send_failed`, `resolved`. `GET /api/alerts?state=open|all`; `POST /api/alerts/{id}/steps`.

**Pulls tables:** `unit(unit_id, name, active)` and `pull_task(task_id, recall_number, unit_id, unit_name, asked_by,
asked_at, due_at)` with `pull_event(event_no, task_id, step, quantity, note, user_name, recorded_at)`, step `confirmed`
(with the quantity removed, 0 for none found) or `cancelled`. `GET /api/pulls?recall=&state=open|all`.

**Jobs** run only with `MEDSIGNAL_JOBS=true`; each run is kept in `job_run` and shown by `GET /api/jobs`.
