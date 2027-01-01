#!/usr/bin/env bash
# Checks a running MedSignal application: waits for it, asks for its pages, and checks that data is refused
# without a sign-in. With an account it also signs in and asks each endpoint the demo uses. Exit status 0
# when every check passes.
#
#   docker/smoke.sh [base URL]        default http://localhost:${MEDSIGNAL_APP_PORT:-8080}
#
# MEDSIGNAL_SMOKE_USER and MEDSIGNAL_SMOKE_PASSWORD name the account; any role will do.
# MEDSIGNAL_SMOKE_WAIT is the number of seconds to wait for the application (default 300).
set -uo pipefail

BASE="${1:-http://localhost:${MEDSIGNAL_APP_PORT:-8080}}"
WAIT="${MEDSIGNAL_SMOKE_WAIT:-300}"
SESSION="$(mktemp)"
trap 'rm -f "$SESSION"' EXIT
failures=0

status() {
  curl -s -o /dev/null -w '%{http_code}' --max-time 20 -b "$SESSION" "$1"
}

# expect <status> <path>...
expect() {
  local wanted="$1" path code
  shift
  for path in "$@"; do
    code="$(status "$BASE$path")"
    if [ "$code" = "$wanted" ]; then
      echo "ok    $code $path"
    else
      echo "FAIL  $code $path (expected $wanted)"
      failures=$((failures + 1))
    fi
  done
}

# prints the sign-in body; the password goes through the environment, not the command line
login_body() {
  local user="${MEDSIGNAL_SMOKE_USER//\\/\\\\}" password="${MEDSIGNAL_SMOKE_PASSWORD//\\/\\\\}"
  printf '{"username":"%s","password":"%s"}' "${user//\"/\\\"}" "${password//\"/\\\"}"
}

echo "waiting up to ${WAIT}s for $BASE/api/ready"
deadline=$((SECONDS + WAIT))
until [ "$(status "$BASE/api/ready")" = "200" ]; do
  if [ "$SECONDS" -ge "$deadline" ]; then
    echo "FAIL  $BASE/api/ready did not answer 200 within ${WAIT}s (last status $(status "$BASE/api/ready"))"
    exit 1
  fi
  sleep 3
done

expect 200 / /login.html /signals.html
expect 401 /api/home /api/health /api/signals /api/changes /api/recalls

if [ -n "${MEDSIGNAL_SMOKE_USER:-}" ] && [ -n "${MEDSIGNAL_SMOKE_PASSWORD:-}" ]; then
  code="$(login_body | curl -s -o /dev/null -w '%{http_code}' --max-time 20 -c "$SESSION" \
    -H 'Content-Type: application/json' --data-binary @- "$BASE/api/auth/login")"
  if [ "$code" = "200" ]; then
    echo "ok    signed in"
    expect 200 /api/home /api/health /api/signals '/api/signals?limit=1' /api/changes '/api/recalls?status=open'
    if curl -s --max-time 20 -b "$SESSION" "$BASE/api/signals?limit=1" | grep -q '"rxcui"'; then
      echo "ok    /api/signals returns at least one signal"
    else
      echo "FAIL  /api/signals returns no signal"
      failures=$((failures + 1))
    fi
  else
    echo "FAIL  sign-in answered $code"
    failures=$((failures + 1))
  fi
else
  echo "skip  published data: set MEDSIGNAL_SMOKE_USER and MEDSIGNAL_SMOKE_PASSWORD to check it"
fi

if [ "$failures" -eq 0 ]; then
  echo "smoke test passed"
else
  echo "smoke test failed: $failures checks"
  exit 1
fi
