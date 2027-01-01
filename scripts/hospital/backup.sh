#!/usr/bin/env bash
# Dumps the database (pg_dump custom format) with a checksum, and keeps the newest ones.
#
#   MEDSIGNAL_BACKUP_DIR       where (default ~/medsignal-backups)
#   MEDSIGNAL_BACKUP_COPY_DIR  a second folder on ANOTHER machine (a mounted share): without it a lost
#                              server loses the backups too
#   MEDSIGNAL_BACKUP_KEEP      how many to keep in each folder (default 30)
#
# Exits non-zero on any failure. The files hold names and password hashes: protect them.
set -euo pipefail
. "$(dirname "$0")/common.sh"
umask 077

dir="${MEDSIGNAL_BACKUP_DIR:-$HOME/medsignal-backups}"
copy="${MEDSIGNAL_BACKUP_COPY_DIR:-}"
keep="${MEDSIGNAL_BACKUP_KEEP:-30}"
case "$keep" in '' | *[!0-9]*) die "MEDSIGNAL_BACKUP_KEEP must be a number" ;; esac
[ "$keep" -ge 1 ] || die "MEDSIGNAL_BACKUP_KEEP must be at least 1"

mkdir -p "$dir"
exec 8>"$dir/.lock"
flock -n 8 || die "another backup is running"

name="medsignal-$(date -u +%Y%m%dT%H%M%SZ).dump"
partial="$dir/$name.partial"
trap 'rm -f "$partial"' EXIT

in_db pg_dump -U postgres -d medsignal -Fc </dev/null >"$partial" || die "pg_dump failed"
[ -s "$partial" ] || die "pg_dump wrote nothing"
in_db pg_restore --list <"$partial" >/dev/null || die "the dump cannot be read back"
[ ! -e "$dir/$name" ] || die "$dir/$name exists already"
mv "$partial" "$dir/$name"
(cd "$dir" && sha256sum "$name" >"$name.sha256")

# newest first by name, which is the time; removes what is beyond `keep`
rotate() {
  find "$1" -maxdepth 1 -type f -name 'medsignal-*.dump' | sort -r | tail -n +"$((keep + 1))" |
    while IFS= read -r old; do rm -f -- "$old" "$old.sha256"; done
}

if [ -n "$copy" ]; then
  [ -d "$copy" ] || die "backup kept in $dir, but the copy folder is missing: $copy"
  cp "$dir/$name" "$dir/$name.sha256" "$copy/" || die "backup kept in $dir, but copying to $copy failed"
  verify_checksum "$copy/$name"
  rotate "$copy"
else
  echo "warning: MEDSIGNAL_BACKUP_COPY_DIR is not set; this backup is on this server only" >&2
fi
rotate "$dir"
echo "backup written: $dir/$name"
