# Shared by the scripts in this folder; not run on its own.
# shellcheck shell=bash

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
EVENT_TABLES="triage_event recall_case_event audit_event alert_event alert_evidence recall_seen pull_event pull_task unit_event check_event site_upload purchase_upload ai_review_event signal_file_load"

die() {
  echo "$(basename "$0"): $*" >&2
  exit 1
}

compose() {
  docker compose -f "$ROOT/docker-compose.hospital.yml" --project-directory "$ROOT" "$@"
}

# a command in the db container; stdin is passed on
in_db() {
  compose exec -T db "$@"
}

# one SQL statement in the database named first; prints the bare result
query() {
  in_db psql -v ON_ERROR_STOP=1 -X -At -U postgres -d "$1" -c "$2" </dev/null
}

# rows of a table, or "-" when the database has no such table
rows_of() {
  local found
  found="$(query "$1" "SELECT to_regclass('public.$2') IS NOT NULL")" || return 1
  if [ "$found" = t ]; then
    query "$1" "SELECT COUNT(*) FROM public.$2"
  else
    echo "-"
  fi
}

verify_checksum() {
  [ -f "$1" ] || die "no such file: $1"
  [ -f "$1.sha256" ] || die "no checksum file: $1.sha256"
  (cd "$(dirname "$1")" && sha256sum -c --quiet "$(basename "$1").sha256") ||
    die "checksum does not match, do not use this file: $1"
}

# waits for the database: the first start of a new server takes a while. Over TCP, because the server that
# only prepares the new folder answers on the socket.
wait_for_db() {
  local tries
  for tries in $(seq 60); do
    if in_db pg_isready -q -h 127.0.0.1 -U postgres -d medsignal </dev/null 2>/dev/null; then return 0; fi
    [ "$tries" -ne 1 ] || echo "waiting for the database ..."
    sleep 1
  done
  die "the database does not answer; start it with: docker compose -f docker-compose.hospital.yml up -d db"
}

# a new database owned by the app's user, filled from the dump file
restore_into() {
  query postgres "CREATE DATABASE $1 OWNER medsignal" >/dev/null || return 1
  query postgres "REVOKE CONNECT, TEMPORARY ON DATABASE $1 FROM PUBLIC" >/dev/null || return 1
  in_db pg_restore --exit-on-error -U postgres -d "$1" <"$2"
}
