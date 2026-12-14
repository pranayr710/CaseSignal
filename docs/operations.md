# Deployment and recovery

CaseSignal runs on Java 17 with SQLite for a local installation or PostgreSQL 17 for shared persistence. Application instances cache tenant state in memory and refresh the event log before reads and commands. Start with one application instance; database concurrency tests are not evidence of unbounded horizontal scalability. A workspace is limited to 10,000 Cases and a process to 64 active workspaces.

## Local authenticated setup

Build with `./mvnw verify` (`.\mvnw.cmd verify` on Windows). Run `java -jar target/casesignal.jar bootstrap --tenant default --username admin --data var` with a unique password in `CASESIGNAL_BOOTSTRAP_PASSWORD`. Remove that environment variable after bootstrap. Start with `java -jar target/casesignal.jar serve --data var`. Open <http://127.0.0.1:8080> and sign in. There are no default credentials. Run bootstrap again with a different tenant identifier to create another isolated workspace.

Use Administration to add users or issue integration keys. Viewer reads, Agent reviews and records responses, Ingestor only imports, and Administrator manages access. Integration keys expire in 1–90 days and cannot administer accounts. Save each key once in the calling application's credential manager. Role changes, deactivation and password changes revoke credentials. Login lockout, per-IP request limits, CSRF protection, strict origins and hashed tokens are enabled in secure mode.

`serve --demo true --data target/demo` is an explicit unauthenticated loopback-only walkthrough. It cannot bind publicly or run in production. `CASESIGNAL_ENABLE_REPLAY=true` enables the 100-case replay for administrators in authenticated local mode. Production disables replay regardless of that setting.

## PostgreSQL and containers

Copy `.env.example` to `.env` and generate a unique `POSTGRES_PASSWORD`. `docker compose build` then `docker compose up -d database` starts a private PostgreSQL service. Bootstrap with a one-off container:

```sh
docker compose run --rm -e CASESIGNAL_BOOTSTRAP_PASSWORD app bootstrap --tenant default --username admin --data /app/var
docker compose up -d
```

Set `CASESIGNAL_BOOTSTRAP_PASSWORD` in your shell before the one-off command, then unset it. The normal application container never receives that variable. The development compose file publishes only `127.0.0.1:8080`. Database storage is a named volume. Do not remove volumes when upgrading.

For a public installation use the standalone `docker compose -f compose.production.yaml` file with `PUBLIC_HOST`, `TLS_EMAIL` and the database password configured. Bootstrap with the same `-f` option before starting all services. Point the hostname's DNS at your server and allow ports 80/443. Caddy obtains TLS certificates; the Java and database ports stay private. This requires your own host and hostname; the software has no licence charge, but infrastructure may cost money. No cloud account or paid service is provisioned by this repository.

The proxy has a fixed address on the dedicated frontend network. Change the subnet if it conflicts with your environment. `CASESIGNAL_TRUSTED_PROXIES` accepts exact proxy IPs only; default is empty. Trust only a direct proxy that replaces incoming `X-Forwarded-For`. Do not publish the application port around that proxy. Only one proxy hop is supported. The origin must match the browser's HTTPS origin. Production requires Secure cookies and explicit HTTPS origins. The supplied network is appropriate for one host; remote databases should use verified TLS, for example `sslmode=verify-full` with a trusted root certificate.

The Dockerfiles and compose configuration are provided for reproducible deployment. Check the validation record for which runtime paths were executed. Pin image digests and configure host patching, disk encryption and secret delivery for your deployment environment.

## Health and diagnosis

`GET /live` checks the process; `GET /ready` checks both database connections without exposing workspace data. Send the configured Host header when probing behind a proxy. `/metrics` exports process-wide Prometheus counters and request-duration buckets with no tenant or customer labels. It requires Viewer, Agent or Administrator access; use a short-lived Viewer service key for scraping. The key can also read its own workspace, so create a dedicated monitoring workspace when that separation is needed. `ops/prometheus.yml` is a configuration template and `ops/alerts.yml` includes availability and error-rate rules. Rotate the key before expiry.

HTTP logs are JSON Lines with request ID, route template, response status and duration; customer descriptions, request bodies and credentials are omitted. Share a request ID when diagnosing a failure. Request bodies are capped at 1 MiB and batches at 1,000 records. HTTP worker count, queue size, connection count and request duration are bounded. An overloaded executor may close excess connections; clients should use bounded exponential backoff with jitter for network failures, 429 and 503. Replay stable case IDs and review decisions after a timeout; a timeout does not prove a mutation failed.

Run a read-only load probe with a Viewer key in `CASESIGNAL_PROBE_KEY`:

```sh
java -cp target/casesignal.jar dev.casesignal.ops.LoadProbe http://127.0.0.1:8080
```

This makes 240 authenticated overview requests at concurrency 8. Results depend on fixture size and hardware; they are not a capacity guarantee. Rate-limit counters are per process. Shared internet deployments should enforce additional limits at the proxy.

## SQLite backup and restore

Generate a private key outside the repository with `backup-keygen --out /private/casesignal.key`. Set `CASESIGNAL_BACKUP_KEY_FILE` to that path. Run `backup --data var --out /backups/workspace.csbk`. AES-256-GCM authenticates the archive; consistent SQLite snapshots are created with `VACUUM INTO`. Filesystem permissions restrict plaintext temporary snapshots to the current user. Identity and event databases are snapshotted sequentially; stop intake during a disaster-recovery checkpoint when a common cutoff is required.

Restore with `restore --source /backups/workspace.csbk --out /recovery/new-workspace`. The target must be new or empty; existing data is never overwritten. Authentication, manifest hashes and SQLite integrity are checked before publishing the result. The combined expanded snapshot limit is 255 MiB. Allow at least 1 GiB of JVM heap for restoring near that limit, and enough temporary disk space. A hard kill can leave private `.backup-*` or `.restore-*` directories; remove those only after checking that no backup or restore process is active.

Restoration disables **all** historical accounts and revokes sessions and API keys. This prevents older credentials or access permissions from becoming valid again. Keep the recovered service offline. Set a new `CASESIGNAL_BOOTSTRAP_PASSWORD`, then run `recover-admin --data /recovery/new-workspace --tenant default --username admin`. This resets an existing user's password and grants administrator access using local filesystem/database authority. Revalidate every user's permissions before reactivating them, and issue fresh integration keys. Repeat recovery for each tenant administrator. Remove the recovery password from the environment before startup.

## PostgreSQL backup and restore

Use a PostgreSQL 17-compatible client and the built Java jar. `ops/backup-postgres.sh NEW_ARCHIVE.cspg` pipes a custom-format `pg_dump` directly into AES-256-GCM authenticated encryption, never a plaintext backup. Set `PGHOST`, `PGPORT`, `PGDATABASE`, `PGUSER`, `PGPASSWORD` (or use a private `.pgpass`), and `CASESIGNAL_BACKUP_KEY_FILE`. Run from the project root or set `CASESIGNAL_JAR` to the built jar. Keep the key on a separate protected volume. The scripts use normal database privileges; they do not install or alter the existing PostgreSQL service.

Create a new empty database for recovery and point the same environment variables at it. Stop all application instances, set `CASESIGNAL_RESTORE_OFFLINE=true`, then run `ops/restore-postgres.sh ARCHIVE.cspg`. Decryption and integrity verification complete in a private temporary directory before a transactional `pg_restore`. Native dumps are limited to 256 MiB; the restore helper allows 1 GiB heap for authentication buffering. The script refuses a target with existing public tables, then quarantines all historical accounts and keys. Run `recover-admin` against the restored JDBC database and revalidate access before startup. A failure before quarantine completes means the service must remain offline.

Keep encrypted backups off the application host and test a restore regularly. Neither event export nor a source-code clone backs up user accounts. An event JSONL export is plaintext confidential data and must be protected separately.

## Upgrade and retention

Back up before upgrading. Existing JSONL logs can be imported atomically with `import-jsonl --source legacy/events.jsonl --tenant default --data var`; retries preserve event identities and the source file is untouched. Never run an older binary against a newer schema without a tested rollback. The initial relational schema is created idempotently; incompatible future schema changes require an explicit migration release.

The audit log deliberately preserves previous case descriptions and decisions. No automatic deletion or legal retention policy is configured. Use anonymized or synthetic records for the demo. Real customer-data rollout requires an organization-specific retention, erasure, access-review and incident-response policy.
