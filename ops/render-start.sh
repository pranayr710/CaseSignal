#!/bin/sh
set -eu
: "${CASESIGNAL_DB_URL:?Configure the persistent PostgreSQL JDBC URL}"
: "${CASESIGNAL_DB_USER:?Configure the database user}"
: "${CASESIGNAL_DB_PASSWORD:?Configure the database password}"
case "$CASESIGNAL_DB_URL" in
  jdbc:postgresql:*) ;;
  *) echo 'Hosted mode requires persistent PostgreSQL storage' >&2; exit 2 ;;
esac
export CASESIGNAL_PRODUCTION=true
export CASESIGNAL_SECURE_COOKIES=true
export CASESIGNAL_ENABLE_REPLAY=false
export CASESIGNAL_ALLOWED_ORIGINS="${CASESIGNAL_ALLOWED_ORIGINS:-${RENDER_EXTERNAL_URL:?Configure the public HTTPS origin}}"
exec java -XX:MaxRAMPercentage=70 -jar /app/casesignal.jar serve \
  --host 0.0.0.0 --port "${PORT:-10000}" --data /app/var --production true
