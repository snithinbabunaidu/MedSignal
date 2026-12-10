#!/usr/bin/env bash
# Checks a running MedSignal application: waits for it, then asks each page and endpoint the demo
# uses. Exit status 0 when every check passes.
#
#   docker/smoke.sh [base URL]        default http://localhost:${MEDSIGNAL_APP_PORT:-8080}
#
# MEDSIGNAL_SMOKE_WAIT is the number of seconds to wait for the application (default 300).
set -uo pipefail

BASE="${1:-http://localhost:${MEDSIGNAL_APP_PORT:-8080}}"
WAIT="${MEDSIGNAL_SMOKE_WAIT:-300}"

status() {
  curl -s -o /dev/null -w '%{http_code}' --max-time 20 "$1"
}

echo "waiting up to ${WAIT}s for $BASE/api/health"
deadline=$((SECONDS + WAIT))
until [ "$(status "$BASE/api/health")" = "200" ]; do
  if [ "$SECONDS" -ge "$deadline" ]; then
    echo "FAIL  $BASE/api/health did not answer 200 within ${WAIT}s (last status $(status "$BASE/api/health"))"
    exit 1
  fi
  sleep 3
done

failures=0
for path in / /signals.html /api/health /api/signals '/api/signals?limit=1' /api/changes '/api/recalls?status=open'; do
  code="$(status "$BASE$path")"
  if [ "$code" = "200" ]; then
    echo "ok    $code $path"
  else
    echo "FAIL  $code $path"
    failures=$((failures + 1))
  fi
done

if curl -s --max-time 20 "$BASE/api/signals?limit=1" | grep -q '"rxcui"'; then
  echo "ok    /api/signals returns at least one signal"
else
  echo "FAIL  /api/signals returns no signal"
  failures=$((failures + 1))
fi

if [ "$failures" -eq 0 ]; then
  echo "smoke test passed"
else
  echo "smoke test failed: $failures checks"
  exit 1
fi
