# CaseSignal

**One outage. Many cases. A clear path back to every customer.**

CaseSignal detects likely shared support incidents, explains which cases belong, lets an agent confirm the links, and tracks customer responses after resolution. It demonstrates the full workflow with 100 synthetic support cases and a Java 17 service that runs without paid APIs or runtime dependencies.

## Try it locally

Requires a **JDK 17+** and internet access for the first Maven dependency download.

```powershell
.\mvnw.cmd verify
java -jar target/casesignal.jar serve --port 8080 --data var
```

Open [localhost:8080](http://127.0.0.1:8080). On Linux/macOS use `./mvnw verify`.

Replay cases, open the proposed incident, inspect the evidence, confirm or reject suggestions, resolve the outage, and record customer responses. Replay again to check duplicate safety. State stays in `var/events.jsonl`; use a different `--data` directory for a fresh demo.

```powershell
java -jar target/casesignal.jar evaluate
java -jar target/casesignal.jar replay-check
```

The replay command verifies unchanged persisted counts after restart. The **56 automated Java tests** also verify customer deduplication, decisions, completed follow-ups and interrupted-command recovery. See the [verification record](docs/verification.md).

## What makes the workflow useful

- **Evidence before action.** Every suggestion carries product, provider, error, burst/time or shared-text evidence.
- **Human approval.** Suggested, confirmed and rejected links are distinct states. Rejected cases remain individual work.
- **Customer-level follow-up.** Only confirmed customers receive tasks, with one task per customer per incident, even for repeated contacts.
- **Durable replay safety.** Natural idempotency keys, an append-only event log, an exclusive writer lock, and recovery regression tests cover more than a repeated button click.
- **Measured tradeoffs.** Structured grouping, TF-IDF text similarity and a conservative hybrid strategy run against separate labels on the same cases.
- **Salesforce path.** An Apex/Lightning adapter calls the Java API through a Named Credential. [Setup and deployment status](salesforce/README.md).

## Architecture

```mermaid
flowchart LR
    Cases[100 synthetic cases] --> API[Java HTTP API]
    LWC[Salesforce LWC] --> Apex[Apex + Named Credential]
    Apex --> API
    API --> Engine[Incident workflow]
    Engine --> Detection[Structured / Text / Hybrid]
    Engine --> Log[(Durable event log)]
    Engine --> Review[Agent confirms or rejects]
    Review --> Resolve[Resolve incident]
    Resolve --> FollowUp[Customer response queue]
    Labels[Separate labels] --> Evaluation[Offline evaluation]
    Detection --> Evaluation
```

The live service uses hybrid detection: a structured burst opens the incident; similar missing-code reports may join it. Explicit different error codes remain separate. Java owns incident state for this demo. The local console uses HTML/CSS/JavaScript; Salesforce's native console uses Apex and LWC.

## Evaluation

The independent sweep covers **20 seeds × 3 thresholds × 3 strategies = 180 measurements**. At the default similarity threshold of 0.35, the measured mean global case-level results are:

| Strategy | Precision | Recall | False-positive rate |
| --- | ---: | ---: | ---: |
| Structured baseline | 99.00% | 75.00% | 0.44% |
| Text similarity | 99.24% | 75.16% | 0.37% |
| Hybrid | 99.09% | 89.22% | 0.44% |

These are synthetic-fixture results, not production accuracy claims. Every unrelated case suggested in any cluster counts toward the global false-positive rate. The hybrid improves recall here by including missing-code reports while retaining explicit error-code boundaries. Seed changes use the same template vocabulary and are not independent real-world validation.

See the [raw measurements and counting rules](eval/README.md). Reproduce the sweep after building:

```powershell
java -cp "target/classes;target/test-classes" dev.casesignal.robustness.EvaluationSweep eval/sensitivity.csv
```

Use `:` instead of `;` for the classpath separator on Linux/macOS.

## Project map

| Path | Purpose |
| --- | --- |
| `src/main/java/dev/casesignal` | Domain, detectors, event log, workflow engine and REST API |
| `src/main/resources/static` | Interactive incident console |
| `src/test/java` | Core, HTTP, adversarial and crash-recovery checks |
| `data` | Deterministic cases and separate ground truth |
| `eval` | Sensitivity report with explicit denominators |
| `salesforce` | Apex bridge, LWC console, Case fields, permission set and mocked Apex tests |
| `docs` | Design review and presentation guide |

## Scope

This is a local, single-workspace portfolio demo. Its unauthenticated HTTP server binds to loopback by default. Production deployment needs authentication, tenant and record visibility boundaries, a transactional datastore, input revision/late-arrival policies, operational monitoring and real held-out evaluation.

The Salesforce package passed a deployment dry run in a free Developer Edition org: **8 components compiled and 4 Apex tests passed**. This validates Apex and LWC compilation with mocked callouts. The package is not installed and live Java connectivity still needs an authenticated HTTPS endpoint and a Named Credential. No customer messages are sent automatically.

Read the [design review](docs/design-review.md) for decisions and limits, or use the [five-minute walkthrough](docs/demo-guide.md) to present the project.
