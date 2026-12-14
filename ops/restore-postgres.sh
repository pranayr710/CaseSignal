#!/usr/bin/env bash
set -euo pipefail
umask 077
: "${PGHOST:?Set the restore PGHOST}" "${PGDATABASE:?Set a new empty PGDATABASE}" "${PGUSER:?Set PGUSER}"
: "${CASESIGNAL_BACKUP_KEY_FILE:?Set the backup key file}"
[[ $# == 1 && -f "$1" ]] || { echo 'Usage: restore-postgres.sh ARCHIVE.gpg' >&2; exit 2; }
[[ "${CASESIGNAL_RESTORE_OFFLINE:-}" == true ]] || { echo 'Stop application instances and set CASESIGNAL_RESTORE_OFFLINE=true' >&2; exit 2; }
command -v pg_restore >/dev/null
command -v gpg >/dev/null
count=$(psql --no-psqlrc --tuples-only --no-align --command="SELECT count(*) FROM information_schema.tables WHERE table_schema='public' AND table_type='BASE TABLE'")
[[ "$count" == 0 ]] || { echo 'Restore target must be a new empty database' >&2; exit 2; }
work=$(mktemp -d)
trap 'rm -f -- "$work/verified.dump"; rmdir -- "$work"' EXIT
# Verify the entire encrypted archive before pg_restore can make any change.
gpg --batch --yes --pinentry-mode loopback --passphrase-file "$CASESIGNAL_BACKUP_KEY_FILE" \
  --output "$work/verified.dump" --decrypt "$1"
pg_restore --list "$work/verified.dump" >/dev/null
pg_restore --exit-on-error --single-transaction --no-owner --no-privileges --dbname="$PGDATABASE" "$work/verified.dump"
# The service remains offline until stale access is quarantined and explicitly recovered.
psql --no-psqlrc --set=ON_ERROR_STOP=1 --single-transaction --command="DELETE FROM cs_sessions; UPDATE cs_api_keys SET active=0; UPDATE cs_users SET active=0,failures=0,locked_until=0;"
echo 'Database restored with all accounts disabled and sessions/keys revoked. Run recover-admin before starting the service.'
