#!/bin/sh
# Run by the PostgreSQL image once, when its data volume is empty. The app gets its own user that is
# not a superuser and owns only its database.
set -eu

[ -n "${MEDSIGNAL_DB_PASSWORD:-}" ] || { echo "MEDSIGNAL_DB_PASSWORD is not set" >&2; exit 1; }

psql -v ON_ERROR_STOP=1 -v pw="$MEDSIGNAL_DB_PASSWORD" --username "$POSTGRES_USER" --dbname postgres <<'SQL'
CREATE ROLE medsignal LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD :'pw';
ALTER DATABASE medsignal OWNER TO medsignal;
REVOKE CONNECT, TEMPORARY ON DATABASE medsignal FROM PUBLIC;
SQL
