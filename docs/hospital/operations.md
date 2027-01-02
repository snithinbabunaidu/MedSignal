# Operations

Commands run in the MedSignal folder. `dc` stands for `docker compose -f docker-compose.hospital.yml`.

## Daily checks (pharmacy, 5 minutes)

1. Home: is the recall data current? The last successful load should be less than a day old.
2. Alerts: anything open or past its due time?
3. Pulls: any unit that has not confirmed?

## Weekly checks (IT)

- `dc ps` shows both services healthy, and `curl -s http://127.0.0.1:8080/api/ready` says `ready`.
- The newest file in the backup folder and in the copy folder is from last night.
- `df -h`: room on the disk.

## Backup

Nightly with cron, as a user who may run Docker:

```
15 2 * * * cd /opt/MedSignal && MEDSIGNAL_BACKUP_COPY_DIR=/mnt/backup/medsignal scripts/hospital/backup.sh >>$HOME/medsignal-backup.log 2>&1
```

Each run writes `medsignal-<UTC time>.dump` and its `.sha256`, keeps the newest 30, and exits non-zero on any failure. Have your monitoring watch that. The app does not warn about old backups. Without `MEDSIGNAL_BACKUP_COPY_DIR` the backups die with the server.

`.env` is not in the backup. Keep a copy of it apart.

## Restore drill

Monthly, and after every upgrade:

```sh
scripts/hospital/check-backup.sh            # newest backup, or name a file
```

It restores into a scratch database, compares the row counts of the event tables with the live ones, and drops the scratch database. A backup may hold fewer rows than live (work done since). It fails if the file is damaged, does not restore, or holds more rows than live: that last case means rows have disappeared from live, or the file is from another install. Write down the date and the result.

## Restore

```sh
scripts/hospital/restore.sh /path/medsignal-<time>.dump
```

It restores into a new database first, shows the row counts, and swaps only when you type `yes`. The database that was live is renamed `medsignal_before_<time>` and kept. Rows recorded after the backup are only in that one: re-enter them from paper. Drop it later, when the pharmacy agrees:
`dc exec db psql -U postgres -c 'DROP DATABASE medsignal_before_<time>'`

**On a new server** (the old one is lost): install Git and Docker, clone the same version, put back the saved `.env`, then

```sh
dc up -d db
scripts/hospital/restore.sh /mnt/backup/medsignal/medsignal-<time>.dump
```

Answer `yes`; the app is built and started. If the script stops halfway through the swap, list the databases with `dc exec db psql -U postgres -l` and rename by hand so that the one you want is called `medsignal`.

These steps were tested on PostgreSQL 17 on 1 January 2027. Run the drill before you need it.

## Load new signals

FDA publishes new reports every quarter. Load the new file with `scripts/hospital/load-signals.sh <file.zip>` while the app runs. The file is checked first. If it is refused, the signals in use stay. Decisions, cases and uploads are kept. With signals loaded, each backup is about 40 MB.

## The recall data is stale

Screens and answers are only as new as the last load. **A stale feed can miss a recall.**

1. Tell the pharmacist on duty. Check new recalls on [fda.gov](https://www.fda.gov/drugs/drug-safety-and-availability/drug-recalls) and with your wholesaler meanwhile.
2. Data health shows the last run of each job and its message.
3. Press "Check the FDA now" on Data health (pharmacist or admin).
4. `dc logs --since 24h app | grep -iE "warn|error"`.
5. From the server: `curl -sI https://api.fda.gov/drug/enforcement.json`. No answer means the network or the proxy; tell IT. An error from FDA means wait and retry.

Home says when the FDA was last checked and warns when that is too long ago.

## Downtime procedure (keep a printed copy in the pharmacy)

When the app is not available:

1. Note the time. Call IT: ______________
2. Check for new recalls **twice a day**: FDA drug recalls page, wholesaler and manufacturer notices.
3. For each recall that may concern us, write on the recall log: recall number, product, NDC, lots, class, date and time, your name.
4. Check shelves, cabinets and unit stock by hand. Call each unit; record who answered, quantity removed (write 0 if none), time.
5. Quarantine removed stock with a label. Follow the hospital's return procedure.
6. Never call a product safe because you found no record of it.
7. When the app is back: enter the confirmations with a note "done on paper at <time>", and keep the paper with the records.

Keep a printed, current list of units and extensions with this page.

## After the server restarts

Both containers start again by themselves (`restart: unless-stopped`). Check `/api/ready`.
