# Installing MedSignal in a hospital

Two containers: the app and PostgreSQL 17. No Spark, no pipeline. The app loads FDA data itself.

This install runs no pipeline. Signals and AI findings come from a signals file: `scripts/hospital/load-signals.sh <file.zip>`. Without one, Home says signals are not published; recalls work all the same. The app calls no AI and needs no AI key.

**Status, read first.** Tested with Docker Desktop on 1 January 2027: install, restart, upgrade, backup and restore. Not yet tested on a separate Linux server. Do one trial install and one restore drill before relying on it. A first build took about 3 minutes.

**Licence: open.** The repository has no LICENSE file yet; both authors have to agree on one. Until then a hospital has no written right to use or change the code. Settle this before a pilot.

## What you need

- A Linux server (a small virtual machine) with Docker Engine and the Compose plugin, Git, and `flock` and `sha256sum` (in most distributions).
- Internet access while installing (images, and the libraries the image build downloads) and afterwards to `api.fda.gov` and `www.fda.gov` over HTTPS.
- A name and a certificate for HTTPS if phones will scan packages.
- A folder on **another machine** (a mounted share) for backups.

## Install with Docker

```sh
git clone https://github.com/snithinbabunaidu/MedSignal.git
cd MedSignal
scripts/hospital/init-env.sh        # writes .env with random passwords and a setup code
docker compose -f docker-compose.hospital.yml up -d --build
docker compose -f docker-compose.hospital.yml ps     # both services "healthy"
curl -s http://127.0.0.1:8080/api/ready              # {"status":"ready"}
```

Then:

1. **Create the first administrator**: open the app in a browser. The page asks for `MEDSIGNAL_SETUP_CODE` from `.env`, so that nobody else can do it first.
2. Create the other accounts on the Admin page.
3. Wait for the first load of recalls (Data health page).
4. Set up the [nightly backup](operations.md#backup) and do the [restore drill](operations.md#restore-drill) once.
5. Keep a copy of `.env` apart from the server.

Compose stops with a message when a password is missing. There are no default passwords. The passwords take effect only when the database volume is first created; editing `.env` later does not change them.

`docker compose down` keeps the data. **`docker compose down -v` deletes the database, audit trail included.**

## HTTPS

The app listens on `127.0.0.1:8080` only and does not do HTTPS. Browsers give a page the camera only over HTTPS (or on the server itself), so phones need it.

- **Recommended: a proxy on the same server.** Install Caddy or nginx and start from [`docker/hospital/Caddyfile.example`](../../docker/hospital/Caddyfile.example) or [`nginx.example.conf`](../../docker/hospital/nginx.example.conf). Leave `MEDSIGNAL_BIND_ADDRESS=127.0.0.1`.
- **An existing hospital proxy or load balancer on another machine.** Set `MEDSIGNAL_BIND_ADDRESS` to the server's internal address and let the firewall accept port 8080 from the proxy only. The hop from proxy to app is then plain HTTP.
- Do not open port 8080 to the hospital network without HTTPS: passwords would travel readable.

Once HTTPS works, set `MEDSIGNAL_COOKIE_SECURE=true` and `MEDSIGNAL_TRUST_PROXY=true` in `.env` and run `up -d` again. The first stops the browser from ever sending the sign-in cookie over plain HTTP. The second counts failed sign-ins by person's computer and not by proxy; set it **only** when every request passes the proxy. The proxy must pass on the `Host` header.

Sign-in was tested through Caddy and nginx with test certificates. Test it again through your own HTTPS address.

## Install without Docker

For a server where Docker is not allowed. You provide PostgreSQL 17, JDK 21 and sbt 1.x.

```sql
-- as the PostgreSQL superuser
CREATE ROLE medsignal LOGIN NOSUPERUSER PASSWORD 'choose one';
CREATE DATABASE medsignal OWNER medsignal;
REVOKE CONNECT ON DATABASE medsignal FROM PUBLIC;
```

```sh
sbt app/assembly
export MEDSIGNAL_SERVING_URL=jdbc:postgresql://localhost:5432/medsignal
export MEDSIGNAL_SERVING_USER=medsignal
export MEDSIGNAL_SERVING_PASSWORD='the one chosen above'
export MEDSIGNAL_APP_HOST=127.0.0.1
export MEDSIGNAL_JOBS=true
java -Dlogback.configurationFile=docker/hospital/logback.xml \
     -cp app/target/scala-3*/medsignal-app-assembly-*.jar medsignal.api.Main
```

Run it under your service manager as a user that is not root, restarting on failure. The backup scripts assume Docker; without it use your database team's `pg_dump` routine.

Without `MEDSIGNAL_SERVING_URL` the app uses an H2 file. That is for development and demos: **H2 does not enforce that event tables only grow.**

## Upgrade

```sh
scripts/hospital/backup.sh
git pull
docker compose -f docker-compose.hospital.yml up -d --build
curl -s http://127.0.0.1:8080/api/ready
```

The app creates new tables and columns at start. To go back, check out the previous version, build again, and if needed [restore](operations.md#restore) the backup taken before.

## Settings

In `.env` beside `docker-compose.hospital.yml`:

| Variable | Default | Meaning |
|---|---|---|
| `MEDSIGNAL_DB_ADMIN_PASSWORD` | none, required | PostgreSQL superuser |
| `MEDSIGNAL_DB_PASSWORD` | none, required | The app's database user `medsignal` |
| `MEDSIGNAL_SETUP_CODE` | none, required | Asked for when the first administrator is created |
| `MEDSIGNAL_COOKIE_SECURE` | `false` | `true` behind HTTPS |
| `MEDSIGNAL_TRUST_PROXY` | `false` | `true` when every request passes a proxy that sets `X-Forwarded-For` |
| `MEDSIGNAL_SITE_NAME` | empty | Hospital name on reports |
| `MEDSIGNAL_TIME_ZONE` | `UTC` | Time zone of reports, such as `America/Chicago` |
| `MEDSIGNAL_PUBLIC_URL` | empty | Address used for links in alert messages |
| `MEDSIGNAL_SESSION_IDLE_MINUTES`, `MEDSIGNAL_SESSION_HOURS` | app's defaults | When a session ends |
| `MEDSIGNAL_PURCHASE_MONTHS` | `24` | How far back purchases are compared |
| `OPENFDA_API_KEY` | empty | Optional key for higher openFDA limits |
| `MEDSIGNAL_BIND_ADDRESS` | `127.0.0.1` | Server address the port is published on |
| `MEDSIGNAL_APP_PORT` | `8080` | Port on the server |
| `MEDSIGNAL_JAVA_OPTIONS` | empty | More Java options. Whether `-Dhttps.proxyHost=...` is enough behind an outgoing web proxy is not verified |

For the backup scripts, in the environment (for example in the cron line):

| Variable | Default | Meaning |
|---|---|---|
| `MEDSIGNAL_BACKUP_DIR` | `~/medsignal-backups` | Where backups are written |
| `MEDSIGNAL_BACKUP_COPY_DIR` | not set | Second folder, on another machine |
| `MEDSIGNAL_BACKUP_KEEP` | `30` | Backups kept in each folder |

Read by the app (the compose file sets the first five for you):

| Variable | Default | Meaning |
|---|---|---|
| `MEDSIGNAL_SERVING_URL`, `_USER`, `_PASSWORD` | H2 file | Database |
| `MEDSIGNAL_APP_PORT` | `8080` | Port |
| `MEDSIGNAL_JOBS` | `false` | `true` loads recalls and raises alerts by itself |
| `MEDSIGNAL_APP_HOST` | `0.0.0.0` | Address to listen on |
| `MEDSIGNAL_DB_WAIT_TRIES` | `30` | Tries at start, 2 seconds apart, before giving up |

## If the only administrator is locked out

Someone with access to the server makes a one-time password, which must be changed at the next sign-in. It is recorded in the audit trail.

```sh
docker compose -f docker-compose.hospital.yml exec app \
  java -cp /opt/medsignal/medsignal-app.jar medsignal.api.auth.ResetAdmin <username>
```

## If it does not start

`docker compose -f docker-compose.hospital.yml logs app` ends with `MedSignal could not start:` and the reason. A refused password usually means `.env` changed after the database volume was created.

Line endings of the files in `docker/hospital/` and `scripts/hospital/` must stay LF; a checkout made on Windows may change them.
