# Verification record

Validation date: **15 December 2026**, Windows, JDK 17, isolated PostgreSQL 17. Automated checks complement code review; they do not establish unrestricted production readiness.

| Check | Executed evidence |
| --- | --- |
| Java suite | Full 130-test run passed with PostgreSQL enabled and no skips; two additional native-archive encryption checks cover round-trip, tampering, wrong keys and overwrite refusal |
| Tenant isolation | Distinct credentials cannot choose another tenant through headers, IDs, revisions or decisions |
| Transaction boundaries | Injected event-store failures roll back commands and in-memory state; incomplete JSONL transactions are discarded |
| Concurrent storage | Four independent engines ingest against one SQLite store without lost or duplicate events; PostgreSQL rollback, tenant isolation and writer checks |
| Identity security | Persisted lockout and expiry, stale-login races, shared password-failure counters, credential revocation, last-admin guard and bounded session counts |
| Proxy and HTTP policy | Trusted proxy literal validation, forged forwarded addresses ignored, right-most trusted address, CSRF, origins, Host validation and role boundaries |
| Session concurrency | 32 parallel session touches over five rounds across two identity-store instances |
| Reviewed evidence | Revisions withdraw obsolete pending links or flag reviewed links; stale revision confirmation returns 409; flagged evidence blocks resolution |
| Late arrivals and merging | Reverse-order intake reconciles undecided incidents; incompatible merges are refused and reviewed decisions retain provenance |
| Recovery | Encrypted SQLite backup restores 100 Cases; wrong keys, tampering and overwrite attempts are rejected; historical users disabled and sessions/keys revoked before publication; offline administrator recovery tested |
| PostgreSQL native recovery | AES-256-GCM backup and transactional restore executed against a disposable PostgreSQL 17 database: 546 events preserved, zero active users/sessions/keys after quarantine; nonempty target refused |
| Holdout evaluation | 117 separate Cases, five incidents, 66 unrelated reports; fixed detector settings; per-incident, overall and pairwise counts and latency; deterministic report round-trip and hand-computed scoring tests |
| Development sensitivity | 180 deterministic measurements, regenerated from the committed counting rules |
| Browser workflow | Authenticated replay, confirmation, revision, resolution gate, acknowledgement, bulk confirmation, resolution, customer completion and unchanged counts after replay |
| Access-management UI | Create a Viewer, issue a service key, show the raw key once and remove it from the workspace after dismissal |
| Responsive and accessibility | Chrome at 1440×1000 and 390×844; no horizontal page overflow; zero automated WCAG A/AA violations on the scanned overview states; no page runtime errors during navigation |
| Salesforce | Eight components installed in a free Developer Edition org; five Apex tests passed with mocked Named Credential callouts, including user-mode evidence filtering, real Case identity, revisions and delegated actor headers |
| Deployment definitions | Both development and production compose files pass `docker compose config --quiet`; production exposes only the TLS proxy |

## Reproduction

Run `./mvnw verify` (`.\mvnw.cmd verify` on Windows). Database checks are intentionally gated: supply `CASESIGNAL_TEST_JDBC_URL`, `CASESIGNAL_TEST_DB_USER` and `CASESIGNAL_TEST_DB_PASSWORD` for a **disposable test database**. Without them, two PostgreSQL checks are skipped and should not be reported as having run. CI has a separate PostgreSQL 17 service job.

`npm ci` installs test tooling only; the runtime console has no npm dependency. Start a fresh authenticated local workspace with replay enabled, then run `npm run test:browser`. Set `CASESIGNAL_BROWSER_URL` and `CASESIGNAL_BROWSER_PASSWORD` to match it. Local checks use installed Chrome; CI installs Chromium. The browser test writes screenshots, accessibility results and a bounded read-only load probe under `target/browser-evidence`. Its fixture password is for disposable synthetic tests only.

CI verifies Java on Windows and Linux, PostgreSQL integration, the reproducible holdout and sensitivity reports, browser workflows, npm dependency advisories and Java CodeQL analysis on the public repository. Check the actual workflow run before citing its status; a configured job is not a passed job.

## Interpretation and remaining validation

Automated accessibility checks cover the states explicitly scanned and do not replace keyboard, assistive-technology or user testing. The local load probe completed 240 authenticated overview reads at concurrency eight against a 100-case synthetic workspace with zero errors: p50 14 ms, p95 25 ms and p99 475 ms in one Windows run. Startup, hardware and fixture affect these values; they do not establish ingestion throughput or an enterprise SLA.

Salesforce metadata compilation and mocked Apex tests are separate from live network connectivity. The adapter setup guide records the live-test status. Case sharing settings vary by org; test restricted users in the intended sharing model before rollout. The service credential is trusted to assert a delegated Salesforce actor.

The live Salesforce callout test is blocked by outbound TCP/UDP 7844 to the Cloudflare tunnel edge. A socket check outside the shell sandbox also could not connect. No live callouts were claimed, no Cases were created for that attempt and no Salesforce secret was stored. The credential metadata template passed a dry run. Temporary Java/tunnel processes were stopped; the reproducible procedure is in `salesforce/scripts/LIVE_VALIDATION.md`. Run it from a network permitting the tunnel, or point the Named Credential at a separately hosted authenticated HTTPS deployment.

The provided Docker definitions were configuration-validated locally; check CI and the deployment environment for image builds and runtime acceptance. TLS certificate issuance and public hosting require environment-specific verification. This project does not provision a permanent public service.

The synthetic holdout measures designed behaviours, not production accuracy. It deliberately includes a slow incident that every strategy misses. Representative anonymized support data, retention/erasure policy, business identity rules, target-environment capacity testing and recovery drills remain deployment acceptance work.
