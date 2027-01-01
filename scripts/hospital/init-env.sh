#!/usr/bin/env bash
# Writes .env for docker-compose.hospital.yml with two random passwords and a setup code. Never replaces an existing file.
set -euo pipefail
. "$(dirname "$0")/common.sh"

target="$ROOT/.env"
[ ! -e "$target" ] || die "$target exists already; it is left as it is"

secret() {
  local value
  value="$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n')"
  [ "${#value}" -eq 48 ] || die "could not make a random password"
  echo "$value"
}

umask 077
admin="$(secret)"
app="$(secret)"
setup="$(secret)"
cat >"$target" <<ENV
# Passwords of the MedSignal hospital install. Keep a copy somewhere safe, apart from this server.
MEDSIGNAL_DB_ADMIN_PASSWORD=$admin
MEDSIGNAL_DB_PASSWORD=$app

# The address the web app listens on. Leave 127.0.0.1 when a proxy on this server does HTTPS.
MEDSIGNAL_BIND_ADDRESS=127.0.0.1
MEDSIGNAL_APP_PORT=8080

# Asked for once, when the first administrator is created in the browser.
MEDSIGNAL_SETUP_CODE=$setup

# Set both to true once an HTTPS proxy is in front; sign-in over plain HTTP then stops working.
MEDSIGNAL_COOKIE_SECURE=false
MEDSIGNAL_TRUST_PROXY=false

# Used in reports and in the links of alert messages.
MEDSIGNAL_SITE_NAME=
MEDSIGNAL_PUBLIC_URL=
MEDSIGNAL_TIME_ZONE=UTC
ENV
echo "wrote $target (readable by you only)"
