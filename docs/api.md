# Local HTTP API

Base URL: `http://127.0.0.1:8080/api`. Requests and responses use UTF-8 JSON. POST requests require `Content-Type: application/json`. The unauthenticated local service is intended for a single development workspace.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/health` | Service status, stored event count and live detector |
| POST | `/cases` | Ingest `{"cases":[...]}`; identical IDs are duplicates, changed payloads are conflicts |
| POST | `/replay` | Ingest the bundled dataset; body `{}` |
| GET | `/cases` | All ingested Cases |
| GET | `/timeline?bucketMinutes=5` | Event-time arrival buckets, coloured by current case/incident mapping |
| GET | `/incidents` | Proposed and resolved incidents with decision counts |
| GET | `/incidents/{id}` | Supporting Cases, reasons, pending review and customer work |
| POST | `/incidents/{id}/links/{caseId}/confirm` | Confirm a suggested link |
| POST | `/incidents/{id}/links/{caseId}/reject` | Preserve the Case as individual work |
| POST | `/incidents/{id}/resolve` | Resolve and create follow-ups for confirmed customers |
| GET | `/followups?status=OPEN` | Open customer responses; omit status to include completed responses |
| POST | `/followups/{id}/complete` | Record the customer response as complete |
| GET | `/evaluation` | Metrics on the bundled labelled fixture, independent of live agent decisions |

Decision, resolve and completion bodies include `{"agent":"demo-agent"}`. Rejection can additionally include a `note`. The agent name is an audit label in the local demo, not authenticated identity. The Salesforce adapter supplies the signed-in Salesforce user ID instead.

## Intake example

```json
{
  "cases": [
    {
      "caseId": "CASE-001",
      "customerId": "CUSTOMER-001",
      "product": "Checkout",
      "errorCode": "PAY-503",
      "provider": "gateway-a",
      "subject": "Payment gateway unavailable",
      "description": "Checkout fails when I submit payment.",
      "createdAt": "2026-03-10T10:02:00Z",
      "channel": "web"
    }
  ]
}
```

Five matching reports inside 30 minutes open a structured incident under the default configuration. Later matches must respect both the 30-minute gap and four-hour maximum span. Missing-code reports can join a structured incident through text evidence. Explicit other codes remain separate.

All mutating commands are retryable. Case IDs and command keys persist in the event log. The first link decision wins; an identical decision is a no-op and a contradictory decision returns HTTP 409. Repeating an interrupted ingest, resolve or late confirmation completes missing derived work. New matching bursts after resolution can form new incidents; previously linked Cases, including rejected Cases, are excluded from re-detection for the resolved incident.

Errors contain `error` and `message` fields. Invalid input returns 400, unknown resources 404, contradictory decisions 409, and unsupported methods 405. Batch input is validated before ingestion. The request body is limited to 1 MiB and a batch to 1,000 Cases. See the Java source for exact field length and identifier rules.
