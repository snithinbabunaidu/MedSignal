#!/usr/bin/env bash
# check-backup.sh [file.dump]   (default: the newest in MEDSIGNAL_BACKUP_DIR)
# The restore drill: restores into a scratch database, compares the row counts of the event tables with
# the live database, and drops the scratch database. Event tables only grow, so a backup may hold
# fewer rows than live, never more. Exits non-zero when the backup cannot be trusted.
set -euo pipefail
. "$(dirname "$0")/common.sh"

dir="${MEDSIGNAL_BACKUP_DIR:-$HOME/medsignal-backups}"
file="${1:-}"
if [ -z "$file" ]; then
  file="$(find "$dir" -maxdepth 1 -type f -name 'medsignal-*.dump' | sort | tail -n 1)"
  [ -n "$file" ] || die "no backup found in $dir"
fi
verify_checksum "$file"
wait_for_db

scratch="medsignal_check_$(date -u +%Y%m%d%H%M%S)_$$"
trap 'query postgres "DROP DATABASE IF EXISTS $scratch" >/dev/null || echo "could not drop $scratch" >&2' EXIT
restore_into "$scratch" "$file" || die "the backup does not restore: $file"

failed=0
printf '%-20s %12s %12s  %s\n' table "in backup" "live now" result
for t in $EVENT_TABLES; do
  back="$(rows_of "$scratch" "$t")" || die "could not count $t in the backup"
  live="$(rows_of medsignal "$t")" || die "could not count $t in the live database"
  if [ "$back" = - ] && [ "$live" = - ]; then
    result="not in this install"
  elif [ "$back" = - ] && [ "$live" = 0 ]; then
    result="ok, empty table of a newer version"
  elif [ "$back" = - ]; then
    result="FAIL: table is not in the backup, make a new one"
    failed=1
  elif [ "$live" = - ]; then
    result="FAIL: table is gone from the live database"
    failed=1
  elif [ "$back" -gt "$live" ]; then
    result="FAIL: live has fewer rows than the backup"
    failed=1
  elif [ "$back" -lt "$live" ]; then
    result="ok, $((live - back)) newer in live"
  else
    result="ok, same"
  fi
  printf '%-20s %12s %12s  %s\n' "$t" "$back" "$live" "$result"
done
[ "$failed" -eq 0 ] || die "check FAILED for $file"
echo "backup restores and agrees: $file"
