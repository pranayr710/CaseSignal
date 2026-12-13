# Verification record

Verified on Windows with Java 17 on 14 December 2026. CI separately runs the Java suite on Windows and Linux.

| Check | Evidence |
| --- | --- |
| Package and Java tests | `mvnw.cmd verify`: 56 tests, 0 failures, 0 errors, 0 skipped |
| Detector boundaries | Separate providers and delimiter-containing fields, bounded spans, explicit decline/product exclusions, deterministic ordering, finite thresholds and scores |
| Input validation | Strict JSON numbers, nesting limits, Arabic-locale-independent fixture identities |
| Interrupted ingestion | A log cut after persisted Cases is repaired by retrying intake |
| Interrupted resolution | A log cut after resolution is repaired by retrying resolution |
| Interrupted late confirmation | A log cut after a late decision is repaired by retrying that decision |
| Rejected-case replay | Rejected Cases do not open another incident after resolution and replay |
| Completed response persistence | Customer task completion survives process restart and repeated input/actions |
| Corrupt event log | A newline-terminated corrupt record fails without silently deleting data; failed opens release their locks |
| CLI replay after restart | First replay: 100 new Cases, 1 incident, 29 suggestions. Second: 100 duplicates, no new Cases/incidents/suggestions/follow-ups |
| Browser workflow | Replay -> reject 1 -> confirm 28 -> resolve -> 25 customer follow-ups -> complete 1 -> 24 outstanding -> replay creates nothing |
| Evaluation | 180 measurements: 20 seeds × 3 thresholds × 3 strategies; explicit global confusion counts in `eval/sensitivity.csv` |
| Salesforce source | XML/source conversion passed; Developer Edition deployment dry run succeeded: 8 components compiled and all 4 Apex tests passed, with mocked Named Credential callouts |

## What remains unverified

The successful Salesforce dry run validates Apex/LWC compilation and mocked Apex tests, without installing metadata. Actual installation, external Named Credential connectivity and production multi-user visibility remain separate steps. Follow the adapter README before claiming a live integration.

The synthetic dataset uses one template family. The report does not establish performance on production Cases. Heavy out-of-order ingestion can split clusters whose proposals were already persisted; there is no merge/revision workflow. Persistence is designed for a small local demo and recovers interrupted commands when those commands are retried; it is not a transactional database or a distributed exactly-once guarantee.
