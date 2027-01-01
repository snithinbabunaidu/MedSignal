#!/usr/bin/env bash
# restore.sh <file.dump>
# Restores into a NEW database first. Only when you type "yes" is it put in the place of the live one,
# which is renamed and kept, not deleted.
set -euo pipefail
. "$(dirname "$0")/common.sh"

[ $# -eq 1 ] || die "usage: restore.sh <file.dump>"
file="$1"
verify_checksum "$file"
wait_for_db

stamp="$(date -u +%Y%m%d%H%M%S)"
new="medsignal_restore_$stamp"
old="medsignal_before_$stamp"

echo "restoring $file into the new database $new ..."
restore_into "$new" "$file" || die "restore failed; the live database was not touched ($new may remain)"

printf '\n%-20s %12s %12s\n' table "in backup" "live now"
for t in $EVENT_TABLES; do
  printf '%-20s %12s %12s\n' "$t" "$(rows_of "$new" "$t")" "$(rows_of medsignal "$t" || echo '?')"
done

[ -t 0 ] || die "not asking without a terminal; the restored copy is in database $new"
echo
echo "Replacing the live database stops the app for a moment."
echo "Everything recorded after this backup will not be in the app (it stays in $old)."
read -r -p "Type yes to put the backup in use: " answer
if [ "$answer" != yes ]; then
  echo "nothing changed; the restored copy is in database $new"
  exit 0
fi

compose stop app
trap 'echo "restore.sh: the swap did not finish. Databases: medsignal, $new, $old. See docs/hospital/operations.md" >&2' ERR
query postgres "SELECT pg_terminate_backend(pid) FROM pg_stat_activity
  WHERE datname IN ('medsignal', '$new') AND pid <> pg_backend_pid()" >/dev/null
if [ "$(query postgres "SELECT COUNT(*) FROM pg_database WHERE datname = 'medsignal'")" = 1 ]; then
  query postgres "ALTER DATABASE medsignal RENAME TO $old" >/dev/null
fi
query postgres "ALTER DATABASE $new RENAME TO medsignal" >/dev/null
compose up -d app
echo "done. The previous database is kept as $old."
