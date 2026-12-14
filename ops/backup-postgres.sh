#!/usr/bin/env bash
set -euo pipefail
umask 077
: "${PGHOST:?Set PGHOST}" "${PGDATABASE:?Set PGDATABASE}" "${PGUSER:?Set PGUSER}"
: "${CASESIGNAL_BACKUP_KEY_FILE:?Set a private backup key file}"
[[ $# == 1 ]] || { echo 'Usage: backup-postgres.sh NEW_ARCHIVE.gpg' >&2; exit 2; }
[[ -f "$CASESIGNAL_BACKUP_KEY_FILE" ]] || { echo 'Backup key file not found' >&2; exit 2; }
[[ ! -e "$1" ]] || { echo 'Refusing to overwrite a backup' >&2; exit 2; }
command -v pg_dump >/dev/null
command -v gpg >/dev/null
parent=$(dirname -- "$1")
mkdir -p -- "$parent"
work=$(mktemp -d "$parent/.pg-backup-XXXXXXXX")
trap 'rm -f -- "$work/archive.gpg"; rmdir -- "$work"' EXIT
# No plaintext database dump is written to disk. pipefail preserves pg_dump failures.
pg_dump --format=custom --no-owner --no-privileges |
  gpg --batch --yes --pinentry-mode loopback --passphrase-file "$CASESIGNAL_BACKUP_KEY_FILE" \
    --symmetric --cipher-algo AES256 --output "$work/archive.gpg"
# Hard-link publication is atomic and refuses an output created by a concurrent backup.
ln -- "$work/archive.gpg" "$1"
echo 'Encrypted database backup created. Keep its key separately.'
