# Security

What protects a MedSignal hospital install, and what does not. Items marked *(not verified)* must be checked in a trial install. The rest is covered by automated tests, or was tried in the running app. The code was reviewed once for security by an AI reviewer on 2027-01-01 and its five findings were fixed; the AI findings pages were added after that review. **No outside person has reviewed or penetration-tested the software.**

## What is protected

- **Sign-in** on every `/api` route except sign-in itself and `/api/ready`; session cookie HttpOnly and SameSite=Strict; roles viewer, pharmacist, admin. Anything not listed for viewers is refused to them. Writes sent from another site are refused.
- **Passwords** have at least 12 characters and are stored as salted PBKDF2. A password given by an admin must be changed at the next sign-in, so that nobody else can act under that name.
- **Lock-out** after repeated failed sign-ins, up to 15 minutes. **Sessions** end after 30 minutes without use and after 12 hours in any case.
- **Request sizes** are limited: 42 MB for files, 256 KB for the rest.
- **Records of what people did only grow.** On PostgreSQL, triggers refuse UPDATE, DELETE and TRUNCATE on the event and upload tables, installed by the app at each start. **H2 has no such protection.** The triggers were tested on PostgreSQL 17: changes and deletions were refused.
- **No patient data** is asked for, and a purchase file with columns that look like patient data is refused. Free-text notes exist: staff must be told not to write patient names in them.
- **Database** has no published port and sits on an internal Docker network. The app connects as a user that is not a superuser.
- **App container** runs as a non-root user, with a read-only file system and no Linux capabilities.
- **No default passwords.** `.env` is written readable by its owner only.
- **Published on 127.0.0.1** until you choose otherwise.
- `/api/ready` answers only `ready` or `not ready`.

## What is not protected

- **No single sign-on** (no SAML, OIDC, LDAP or Active Directory) and no multi-factor sign-in. Accounts are local: remove leavers by hand.
- **The triggers do not stop a database administrator.** A PostgreSQL superuser, or the owner of the tables (the app's own user), can disable or drop them. Someone with root on the server can do anything. Off-server backups are how tampering would be noticed.
- **No encryption at rest** by the app: use encrypted disks and encrypted backup storage.
- **Backups** are not encrypted and contain user names and password hashes.
- **HTTPS** is yours to set up ([install.md](install.md#https)).
- **No high availability.** One server; recovery is by restore.
- **Lock-out counts are kept in memory**: a restart forgets them.

## Threats

| Threat | What limits it | What is left |
|---|---|---|
| Someone on the network reads passwords | HTTPS proxy; default bind to 127.0.0.1 | Opening port 8080 without HTTPS |
| Password guessing | Lock-out, 12 characters or more | No MFA |
| Shared ward PC left signed in | Sign-out after 30 minutes without use | The minutes before; use the hospital's screen lock |
| A user hides what they did | Append-only tables | Database administrators |
| Server lost or ransomware | Off-server backups | Only if the copy folder is set and the share cannot be rewritten by the server; keep snapshots or offline copies |
| Wrong or missing FDA data | Stale warning, early notices | See [demo-script.md](demo-script.md#hard-questions) on missed recalls |
| Fake data served as FDA | HTTPS to FDA | No signature on FDA data |
| Malicious upload file | Size, column and value checks; exported cells cannot start a formula | Upload only files you made |
| Tampered software | Build from a known commit | Images are pinned by tag, not by digest; dependencies are not audited here |

## What leaves the building

- HTTPS requests to **FDA** (`api.fda.gov`, `www.fda.gov`) for recalls, early notices and shortages. Checking a package or listing alternatives sends the drug code or the ingredient name there. Lots, quantities and names of people are not sent.
- The **alert webhook**, only if an administrator sets one. Check what it sends before you point it outside the hospital.
- **The app calls no AI.** Only the data pipeline can, and this install does not run one. Where a pipeline is run, it sends requests to Anthropic's API only when somebody turns the AI reader on (`MEDSIGNAL_SECONDREADER_ENABLED=true` and an API key; off by default) or runs its scoring command by hand. A request holds fixed instructions, a section name and the text of that section of a public DailyMed label. No purchase, recall record, user name or patient data is sent. The labels chosen are those of the drugs in the pipeline's formulary file, so the requests show which drugs are on it.
- The design sends nothing else: no telemetry, no page files from other sites. Confirm with your firewall during the pilot.
- At install and upgrade only: container images and build libraries are downloaded.

## Keep it safe

Update the server and rebuild the images regularly (`docker compose ... build --pull`), limit who has shell access, and send the container logs to your log system if you have one.
