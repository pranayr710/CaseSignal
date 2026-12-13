# A five-minute CaseSignal demo

## Before presenting

Run the automated checks and start the local console. Use the synthetic fixture only. Reset demo state before the presentation, never between the first replay and the duplicate check. Keep a terminal ready to show test results. Do not describe the console as a live Salesforce deployment unless it has actually been deployed and tested in your org.

## Walkthrough

| Time | Action | What to explain |
| --- | --- | --- |
| 0:00 | Open the console with empty state | Support agents see separate cases even when the cause is shared |
| 0:30 | Replay the labelled support cases | Event timestamps drive the timeline; the payment outage produces a burst |
| 1:15 | Open the proposed incident | Product, provider, error and time support the suggestion; this is a proposal |
| 2:00 | Review cases and reject an unrelated billing issue | Similar wording is evidence, not authority; unrelated work must remain actionable |
| 2:45 | Confirm the related links | Agent approval is the boundary before incident work affects customers |
| 3:15 | Resolve the incident | Confirmed customers now need a response; one customer can have multiple cases |
| 3:45 | Complete one follow-up | The console tracks outstanding customer work instead of merely declaring the outage fixed |
| 4:00 | Replay the same events | Case, link and follow-up counts stay stable, and the completed response stays completed |
| 4:30 | Show metrics and tests | Explain the structured baseline, similarity comparator and synthetic-data limitation |

## Questions to be ready for

**Why Java?** The service is independent from Salesforce UI technology, and Java supports a typed domain model and robust persistence/concurrency patterns. Native Salesforce UI code remains Apex/LWC.

**Why not automatically link everything?** A false incident link can hide an individual billing problem. Explicit evidence and an agent decision preserve accountability.

**How do you know the replay is safe?** Stable identities, persisted decisions and uniqueness checks provide the mechanism; repeat-event, repeat-action and restart tests supply evidence. Point to the actual tests and state the storage limitations.

**Does this prove production accuracy?** No. The labelled fixture measures reproducible behaviour on synthetic cases. Real deployment needs held-out, redacted cases, threshold tuning, tenant isolation, monitored drift and an operational late-event policy.

**What would you do next?** Pick the next change based on evidence: improve the highest false-positive category, validate the Salesforce adapter in a development org, or replace demo persistence with a transactional database. Extra intake channels can follow the core workflow.

## Portfolio claims

Use measured facts in the README and resume: number of synthetic events replayed, strategy comparison, actual test counts and verified replay behaviour. Avoid invented business savings, fake production customers, claims of guaranteed accuracy, or promises of a hiring outcome. A short recording of the complete workflow is stronger than a long feature list.
