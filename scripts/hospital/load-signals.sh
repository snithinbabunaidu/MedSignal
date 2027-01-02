#!/usr/bin/env bash
# load-signals.sh <file.zip> [--older]
# Loads a signals file into the running install. The file is checked first and then replaces the signals
# in use in one step; until that is done, and when it fails, the app keeps showing the previous ones.
# Recalls, cases, decisions and uploads are not touched. --older allows a file older than the one in use.
set -euo pipefail
. "$(dirname "$0")/common.sh"

[ $# -ge 1 ] && [ $# -le 2 ] && [ "${2:---older}" = --older ] || die "usage: load-signals.sh <file.zip> [--older]"
file="$1"
[ -f "$file" ] || die "no such file: $file"
if [ -f "$file.sha256" ]; then verify_checksum "$file"; fi

echo "loading $file, this can take a few minutes ..."
compose exec -T app java -cp /opt/medsignal/medsignal-app.jar medsignal.api.signalfile.LoadSignals - "--name=$(basename "$file")" "${@:2}" <"$file" ||
  die "nothing was loaded; the signals in use are unchanged"
