# CaseSignal design review

Updated 15 December 2026. The design controls below are now implemented: authenticated tenant/role boundaries, transactional SQLite/PostgreSQL event storage, revisions, review flags, late-arrival reconciliation, compatible merging, audit queries, monitoring and encrypted recovery. The [verification record](verification.md) separates tested paths from deployment acceptance work. The numbered design discussion is rationale, not an outstanding implementation checklist.

## Verdict

Build it. The core problem is concrete, the workflow is easy to demonstrate, and the difficult parts are useful engineering work: false positives, event-time detection, human approval, and durable idempotency. Java is suitable for the service. Salesforce still requires Apex and Lightning Web Components for a native console; an all-Java console is a standalone alternative, not a native Salesforce implementation.

## Product boundary

CaseSignal proposes an incident and supporting cases. An agent decides which cases belong. Resolving an incident creates a queue of customer responses; it does not send messages or silently close cases. Billing disputes, refunds and individual card declines must remain independently actionable.

The first release needs one coherent local demo before adding Dialogflow, generative summaries, routing automation or additional intake channels. Existing Models API code proves familiarity with Apex callouts, but does not establish accuracy for incident detection. Keep deterministic evidence available even if a model is added later.

## Acceptance criteria

| Scenario | Required evidence |
| --- | --- |
| Replay 100 labelled cases | Timeline shows event-time arrival and the outage burst; unrelated cases remain visible |
| Propose an incident | Five distinct reports by default in a bounded time window; evidence includes product, provider, error family and temporal proximity |
| Review a suggestion | Each case has explicit matching evidence; the operator can confirm or reject it |
| Resolve | Only confirmed customers receive pending follow-up work; suggestions alone produce no tasks |
| Repeat input | Stable case/event identity prevents additional links or tasks |
| Repeat after restart | Persisted identities and decisions survive process restart |
| Repeat an action | Double confirmation, resolution and task completion preserve state |
| Bad input | Invalid timestamps, empty identifiers and unknown resources produce clear client errors |
| Competing requests | Concurrent ingest/approval does not break uniqueness or lose decisions |
| Baseline comparison | Both strategies use the same labels and chronological replay, with thresholds and limitations stated |

## Design improvements that matter

1. Use event timestamps rather than the machine clock for replay. A real ingestion service also needs an explicit late-arrival policy and source revisions.
2. Include provider in the structured grouping key. Two payment providers can fail with identical error codes.
3. Avoid transitive time chaining: a stream arriving every nine minutes must not make a ten-minute incident last forever. Define the anchor/window rule.
4. Model suggestion and confirmation separately. Store rejected suggestions so replay cannot reintroduce them as new decisions.
5. Give each follow-up a stable incident/customer identity. Multiple cases from one customer should not create multiple customer responses. Never overwrite a completed task on replay.
6. Persist before returning success. In production, use database uniqueness constraints and transactions for case ingestion, links, resolution and follow-ups.
7. Record who approved or rejected a link and when. A confidence score alone is insufficient for an audit trail.
8. Bind the unauthenticated local demo to loopback. Public deployment needs authentication, tenant boundaries, authorization and a persistent transactional datastore.

## Evaluation protocol

Evaluate the structured rule and text similarity on the same labelled cases. Keep incident labels out of detection inputs. Report true positives, false positives, false negatives, precision, recall and false-positive rate with their denominators; show N/A when a denominator is zero. Measure detection delay from the first related event to the threshold-crossing event, separately from processing latency.

Synthetic labels validate behaviour on the fixture, not production accuracy. Document how text variants, distractors, missing metadata and repeated customer contacts were constructed. Freeze thresholds before reporting results, and add a second fixture with different vocabulary and failure patterns before claiming generalization. TF-IDF is a useful interpretable comparator, not proof that a large model is needed.

## Salesforce integration

Use LWC -> Apex -> Java over a Named Credential. Query Cases in user mode and enforce object/field permissions; `with sharing` alone does not enforce CRUD/FLS. Avoid sending customer emails or full conversations when product, error and redacted descriptions are sufficient. Use unique external IDs for synchronized incidents and links. An integration that only calls the Java service must be described as an adapter, not as complete Salesforce record synchronization.

Deployment and Apex test success require an explicitly selected Salesforce development org. Do not deploy into an unrelated org merely because it is authenticated locally.

## Interview story

Show a short sequence: burst arrives -> evidence explains suggestions -> agent rejects a convincing distractor -> confirmed customers receive follow-ups -> one customer is marked contacted -> replay and restart preserve counts and completion. Explain one tradeoff and one remaining limitation. Observable correctness is more persuasive than unsupported accuracy or hiring claims.

## References checked

- [LWC Apex integration](https://developer.salesforce.com/docs/platform/lwc/guide/data-api-calls-apex.html)
- [Apex Named Credentials](https://developer.salesforce.com/docs/platform/apex-dev/references/apex-dev/apex-callouts-named-credentials.html)
- [Secure Apex for LWC](https://developer.salesforce.com/docs/platform/lwc/guide/apex-security.html)
- [External ID upsert](https://developer.salesforce.com/docs/platform/api-rest/guide/resources-sobject-upsert-patch.html)
- [Spring Boot requirements](https://docs.spring.io/spring-boot/system-requirements.html)
