# CaseSignal

**One outage. Many cases. A clear path back to every customer.**

CaseSignal helps support teams turn a burst of separate reports into one coordinated investigation. It proposes a shared incident, explains each suggested link, keeps an agent in control, and tracks which confirmed customers still need a response after recovery.

Java 17 owns detection and workflow state. A browser console and a Salesforce Apex/Lightning console share the API. SQLite and PostgreSQL persistence, workspace isolation, role-based access, versioned evidence, audited decisions and encrypted recovery make the workflow more than a dashboard mockup. No paid inference API is required.

![Incident workspace](docs/images/workspace.png)

## Run the walkthrough

Requires JDK 17+. Maven downloads dependencies on the first build.

```powershell
.\mvnw.cmd verify
java -jar target/casesignal.jar serve --demo true --data target/demo
```

Open [localhost:8080](http://127.0.0.1:8080). On Linux/macOS use `./mvnw verify`. Demo mode is explicitly restricted to loopback. Choose **Replay 100 cases**, open the shared incident, inspect the evidence, confirm or reject suggestions, resolve the outage, and mark customers contacted. Replay again: existing links, responses and completed work remain unchanged.

For authenticated use, set a unique password in `CASESIGNAL_BOOTSTRAP_PASSWORD`, then run:

```powershell
java -jar target/casesignal.jar bootstrap --tenant default --username admin --data var
java -jar target/casesignal.jar serve --data var
```

Remove the bootstrap password from the environment after creating the administrator. There are no default credentials. See [deployment and recovery](docs/operations.md) for PostgreSQL, Docker, HTTPS, credentials and backups.

## The decisions behind the workflow

- **Explainable suggestions.** Product, provider, error family, burst timing and shared-text evidence accompany every proposed link. Scores are evidence strengths, not calibrated probabilities.
- **Human review.** Confirm, preserve individual work, withdraw a link, or acknowledge changed evidence. A case revision can flag an existing decision for review; unresolved flags block resolution.
- **Safe recovery and retries.** Multi-event commands commit atomically. Stable event keys, concurrent-writer tests, interrupted-write recovery and repeated imports guard against duplicated work.
- **Late evidence.** Out-of-order intake reconciles overlapping undecided investigations. Administrators can merge compatible open incidents while retaining decisions and provenance.
- **Customer-level completion.** Only confirmed customers receive response work, deduplicated per customer and incident. Completing a response records that contact happened; the system does not send a message.
- **Workspace boundaries.** Sessions and expiring service keys carry tenant and role. The server derives actors from authenticated identities. Salesforce reads filter supporting Cases through user-mode sharing checks.

## Measured results

The separate synthetic holdout contains **117 cases, 5 incidents and 66 unrelated reports**, including late arrivals, different providers, empty descriptions, confusing wording and a slow incident below the burst threshold. Detector settings were frozen before this holdout was written.

| Strategy | Incidents found | Related-case recall | Precision | Unrelated reports linked | Duplicate incidents |
| --- | ---: | ---: | ---: | ---: | ---: |
| Structured baseline | 4 / 5 | 74.5% | 100% | 0 / 66 | 0 |
| Text similarity | 3 / 5 | 51.0% | 100% | 0 / 66 | 2 |
| Hybrid | 4 / 5 | 84.3% | 100% | 0 / 66 | 0 |

The hybrid misses the slow subscription trickle and several reports without an error code. Its detected incidents take 3.3–13.8 minutes from onset in this simulation. These are designed synthetic scenarios from the same team, not real-world accuracy or a production latency guarantee. The evaluator re-runs detection on arrival prefixes; engine reconciliation and review behaviour have separate workflow tests.

The console includes per-incident results, pairwise metrics, exact denominators, methodology, misses and JSON export. Reproduce the holdout after building:

```powershell
java -cp target/casesignal.jar dev.casesignal.eval.HoldoutBenchmark --data data/holdout --out target/holdout.json
java -jar target/casesignal.jar replay-check
```

The [evaluation guide](eval/README.md) also covers the 180-measurement development sensitivity sweep. Different seeds of the development generator share templates and are not an independent holdout.

## Architecture

```mermaid
flowchart LR
    CRM[Salesforce Cases] --> Apex[Apex + Named Credential]
    Apex --> API[Authenticated Java API]
    Console[Incident console] --> API
    API --> Tenant[Tenant and role boundary]
    Tenant --> Engine[Transactional workflow]
    Engine --> Detection[Structured / TF-IDF / Hybrid]
    Engine --> Store[(SQLite or PostgreSQL event store)]
    Engine --> Review[Agent reviews evidence]
    Review --> Resolution[Resolve shared incident]
    Resolution --> Responses[Customer response queue]
    Holdout[Separate cases, labels and arrival times] --> Evaluation[Offline benchmark]
    Detection --> Evaluation
```

The hybrid uses structured metadata to establish a burst, then cautiously admits similar reports with missing metadata. PAY-503 and PAY-504 belong to an explicit availability family; declines, promo failures, different products and known different providers remain separate. No labels enter live detection.

## Salesforce

The Salesforce package includes Apex, the **CaseSignal Console** tab, three Case fields, operator permissions and mocked callout tests. A free Developer Edition org connects to the hosted Java service through an encrypted Named Credential. The live walkthrough confirmed six related Cases, excluded one unrelated billing Case and created six customer follow-ups. Replay preserved the five responses still due after one was marked complete. [Salesforce setup](salesforce/README.md) · [Verification](docs/verification.md) · [Hosted console](https://casesignal-mbx6.onrender.com)

## Engineering evidence

The [verification record](docs/verification.md) states exactly what was executed: Java checks, PostgreSQL integration, crash/retry regressions, encrypted recovery, browser workflows, mobile layout, accessibility and Salesforce compilation/tests. CI runs the repeatable checks on changes. [Operations](docs/operations.md) covers bounded resources, monitoring, deployment and recovery; [API documentation](docs/api.md) describes the workflow contract.

This is a portfolio application with a defined operating envelope, not a certified enterprise service. Real customer rollout still requires representative accuracy testing, business-specific identity and retention policies, infrastructure review and a restore drill in the target environment. Dialogflow intake and outbound notifications remain optional extensions. No customer message or Salesforce Case closure happens automatically.

Use the [five-minute demo](docs/demo-guide.md) to present the project and its tradeoffs.
