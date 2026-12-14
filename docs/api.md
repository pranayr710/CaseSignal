# HTTP API

Base path `/api`. Requests and responses use UTF-8 JSON. Mutations require `Content-Type: application/json`. Secure mode is the default; only explicit `serve --demo true` uses the legacy loopback-only audit labels.

## Credentials and boundaries

`POST /auth/login` accepts `{ "tenant":"default", "username":"admin", "password":"..." }`. It sets an HttpOnly, SameSite=Strict session cookie and returns `principal`, `csrfToken`, expiry and capability flags. Keep the CSRF token in memory. Include it as `X-CSRF-Token` on every session mutation. `GET /auth/me` refreshes the browser's view of the current identity and capabilities. `POST /auth/logout` ends the session. `POST /auth/password` accepts `currentPassword` and `password`, then revokes sessions and integration keys created by that user.

Integrations send `Authorization: Bearer <service-key>`. Keys are shown once when an administrator creates them, stored only as hashes, tenant-bound, role-scoped and expire within 90 days. Service keys cannot administer accounts or change passwords. Do not combine a cookie and a bearer token. Cross-origin browser requests are rejected; credentialed mutation requests must satisfy origin and CSRF policy. No tenant header or actor field can override the authenticated principal.

Viewer reads, Agent reviews and completes response work, Ingestor only imports Cases, Administrator also manages users and keys. Agent and Administrator may import. `X-CaseSignal-Actor` is accepted only on service calls and must be a Salesforce user ID; the audit actor retains the service identity plus the delegated ID. This header is asserted by a trusted Apex bridge, not an independently authenticated Salesforce user token.

## Workflow endpoints

| Method | Path | Contract |
| --- | --- | --- |
| GET | `/health` | Stored event count and detector; authenticated read |
| GET | `/overview` | Counts across the authenticated workspace |
| POST | `/cases` | `{ "cases":[...] }`; exact retries are duplicates; changed content requires a revision |
| GET | `/cases?q=checkout&limit=25&offset=0` | Searchable, paginated Case inbox |
| GET | `/cases/{id}` | Current Case with `revision` |
| POST | `/cases/{id}/revisions` | `{ "expectedRevision":1, "case":{...}, "note":"..." }` |
| GET | `/timeline?bucketMinutes=5` | Event-time buckets and current incident mapping |
| GET | `/incidents?status=OPEN` | Paginated investigations, including resolved and merged when unfiltered |
| GET | `/incidents/{id}` | Evidence, revision numbers, review flags and customer response work |
| POST | `/incidents/{id}/links/{caseId}/confirm` | `{ "expectedRevision":1, "note":"..." }`; authenticated mode requires the revision reviewed |
| POST | `/incidents/{id}/links/{caseId}/reject` | Same contract; preserve individual work |
| POST | `/incidents/{id}/links/{caseId}/acknowledge` | Keep a prior decision after reviewing revised evidence; `expectedRevision` and `note` |
| POST | `/incidents/{id}/links/{caseId}/unlink` | Withdraw a confirmed link from an open investigation; `note` |
| POST | `/incidents/{id}/merge` | Administrator; `{ "targetId":"...", "note":"..." }`; compatible open investigations only |
| POST | `/incidents/{id}/resolve` | Create customer response work for confirmed links; blocks unresolved evidence flags |
| GET | `/followups?status=OPEN` | Paginated response queue; omit status for all, or use `DONE` |
| GET | `/followups/{id}` | One customer response record |
| POST | `/followups/{id}/complete` | Record completed contact; sends no message |
| GET | `/audit?incidentId=...&caseId=...&limit=100` | Most recent matching intake, revision and workflow events |
| GET | `/evaluation` | Cached development and bundled holdout results, independent of workspace decisions |
| POST | `/replay` | Administrator; explicitly enabled local development only; always disabled in production |

Paginated responses contain the named list, `total`, `limit`, `offset` and `hasMore`. Default limit is 100, maximum 500. Follow the pagination fields rather than treating the first page as all records. Timeline bucket size expands for long spans to keep the response bounded.

## Case shape

```json
{
  "caseId":"CASE-001",
  "customerId":"CUSTOMER-001",
  "product":"Checkout",
  "errorCode":"PAY-503",
  "provider":"gateway-a",
  "subject":"Payment gateway unavailable",
  "description":"Checkout fails when I submit payment.",
  "createdAt":"2026-03-10T10:02:00Z",
  "channel":"web"
}
```

Case ID, customer identity and creation time stay stable across revisions. Product, error, provider, subject, description and channel can change with optimistic revision checks. Pending links that no longer fit are withdrawn; reviewed links are flagged rather than silently moved. Completed response work is preserved. An identical revision retry is idempotent; an obsolete, different revision returns 409.

The default structured burst needs five reports within 30 minutes, with a four-hour maximum span. Product and known provider remain boundaries. PAY-503 and PAY-504 share an explicitly configured availability family; PAY-402 and promo failures do not. Missing-code reports can join through text evidence. Late input can reconcile undecided duplicate incidents; reviewed conflicts require explicit compatible merging.

## Administration

Interactive administrators can list/create `/admin/users`, change a user's role and active flag with `PATCH /admin/users/{userId}`, list/create `/admin/keys`, revoke with `DELETE /admin/keys/{keyId}`, and query `/admin/audit`. Key creation accepts `label`, `role` (VIEWER, AGENT or INGESTOR), and `days` (1–90); its `token` appears only in the creation response. User creation accepts username, password and role. User updates require both role and boolean active. The last active administrator cannot be removed.

## Retries, limits and errors

Commands are persisted transactionally before success. Stable keys make repeated intake, decisions, resolution and completion safe. The first decision wins until revised evidence explicitly permits another review. A repeated action never reopens completed work. Network timeout means the result is unknown: query current state, then retry the identical command if needed. Apply bounded exponential backoff with jitter to 429, 503 and connection failures.

Errors have `error` and `message`, plus an `X-Request-ID` response header. Typical statuses are 400 invalid input, 401 invalid credentials, 403 insufficient access/origin/CSRF, 404 unknown or tenant-invisible resource, 409 stale or incompatible state, 413 capacity/body limit, 415 incorrect content type, and 429 throttling/lockout. The server limits bodies to 1 MiB, imports to 1,000 records, a workspace to 10,000 Cases and a process to 64 active workspaces. Database uniqueness prevents duplicate events; the HTTP capacity guard is per process and is not a global distributed quota.

Outside `/api`, `GET /live` and `/ready` provide minimal probes. `/metrics` requires read access and exposes only process-wide aggregate counters without customer or tenant labels. See [operations](operations.md) for deployment, proxy trust and recovery.
