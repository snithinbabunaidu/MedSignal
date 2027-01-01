#!/usr/bin/env bash
# One command for a demo: builds the app, starts it on this machine, loads the FDA's recalls and fills in a
# made-up hospital. Needs Java 21 and sbt, no Docker. Ctrl+C stops it; the same command goes on with what was there.
#
#   scripts/hospital/demo/start.sh            go on, or begin
#   scripts/hospital/demo/start.sh --fresh    forget the last demo first
#
# MEDSIGNAL_DEMO_PORT (8100), MEDSIGNAL_DEMO_HOST (127.0.0.1) and MEDSIGNAL_DEMO_DIR change where it runs.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../../.."

fresh=false
case "${1:-}" in
  "") ;;
  --fresh) fresh=true ;;
  *) echo "usage: $0 [--fresh]" >&2; exit 2 ;;
esac

port="${MEDSIGNAL_DEMO_PORT:-8100}"
dir="${MEDSIGNAL_DEMO_DIR:-$PWD/data/serving/demo}"
host="${MEDSIGNAL_DEMO_HOST:-127.0.0.1}"
url="http://127.0.0.1:$port"
for tool in java sbt python3 curl; do
  command -v "$tool" >/dev/null || { echo "$tool is needed and was not found" >&2; exit 1; }
done
if curl -s -o /dev/null -m 2 "$url/"; then
  echo "Something already answers on port $port. Stop it, or set MEDSIGNAL_DEMO_PORT." >&2
  exit 1
fi
# under WSL a page on 127.0.0.1 cannot be opened from Windows
if [ -z "${MEDSIGNAL_DEMO_HOST:-}" ] && grep -qi microsoft /proc/version 2>/dev/null; then
  host=0.0.0.0
  echo "WSL: listening on every address of this Linux so that Windows can open the page."
fi

mkdir -p "$dir"
if $fresh; then rm -f "$dir"/medsignal.*.db "$dir/demo-accounts.txt"; fi

echo "Building the app..."
sbt -batch app/assembly >"$dir/build.log" 2>&1 || { tail -20 "$dir/build.log"; exit 1; }
cp app/target/scala-3*/medsignal-app-assembly-*.jar "$dir/app.jar"

export MEDSIGNAL_APP_HOST="$host" MEDSIGNAL_APP_PORT="$port" MEDSIGNAL_JOBS=true
export MEDSIGNAL_SITE_NAME="${MEDSIGNAL_SITE_NAME:-Lakeside Demo Hospital}"
export MEDSIGNAL_TIME_ZONE="${MEDSIGNAL_TIME_ZONE:-America/New_York}"
export MEDSIGNAL_SERVING_URL="jdbc:h2:file:$dir/medsignal;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
java -Xmx1g -cp "$dir/app.jar" medsignal.api.Main >"$dir/app.log" 2>&1 &
app=$!
trap 'kill "$app" 2>/dev/null; wait "$app" 2>/dev/null || true' EXIT
trap 'exit 130' INT TERM

for _ in $(seq 60); do
  curl -fs -o /dev/null -m 2 "$url/api/ready" && break
  kill -0 "$app" 2>/dev/null || { tail -20 "$dir/app.log"; exit 1; }
  sleep 1
done
if [ ! -f "$dir/demo-accounts.txt" ]; then
  python3 scripts/hospital/demo/seed.py --url "$url" --accounts "$dir/demo-accounts.txt"
fi

echo
echo "Ready: http://localhost:$port"
echo "Accounts (role, username, password): $dir/demo-accounts.txt"
echo "What to show: docs/hospital/demo-script.md.  Ctrl+C stops the demo."
wait "$app"
