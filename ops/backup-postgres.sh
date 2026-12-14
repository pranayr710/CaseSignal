#!/usr/bin/env bash
set -euo pipefail
umask 077
: "${PGHOST:?Set PGHOST}" "${PGDATABASE:?Set PGDATABASE}" "${PGUSER:?Set PGUSER}"
: "${CASESIGNAL_BACKUP_KEY_FILE:?Set a private backup key file}"
[[ $# == 1 ]] || { echo 'Usage: backup-postgres.sh NEW_ARCHIVE.cspg' >&2; exit 2; }
[[ -f "$CASESIGNAL_BACKUP_KEY_FILE" ]] || { echo 'Backup key file not found' >&2; exit 2; }
[[ ! -e "$1" ]] || { echo 'Refusing to overwrite a backup' >&2; exit 2; }
command -v pg_dump >/dev/null
command -v java >/dev/null
jar=${CASESIGNAL_JAR:-target/casesignal.jar}
[[ -f "$jar" ]] || { echo 'Build the jar first or set CASESIGNAL_JAR' >&2; exit 2; }
parent=$(dirname -- "$1")
mkdir -p -- "$parent"
work=$(mktemp -d "$parent/.pg-backup-XXXXXXXX")
trap 'rm -f -- "$work/archive.cspg"; rmdir -- "$work"' EXIT
# No plaintext database dump is written to disk. pipefail preserves pg_dump failures.
pg_dump --format=custom --no-owner --no-privileges |
  java -cp "$jar" dev.casesignal.ops.ArchiveCrypto encrypt "$work/archive.cspg"
# Hard-link publication is atomic and refuses an output created by a concurrent backup.
ln -- "$work/archive.cspg" "$1"
echo 'Encrypted database backup created. Keep its key separately.'
