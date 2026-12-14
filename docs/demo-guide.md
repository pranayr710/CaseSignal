# A five-minute CaseSignal demo

Build and verify before presenting. Start `java -jar target/casesignal.jar serve --demo true --data target/presentation-01` with a new directory for an empty walkthrough. Keep that same directory between the first replay and the duplicate check. Use synthetic records only. For an access-control demo, prepare an authenticated workspace instead and enable local administrator replay.

| Time | Action | Point to make |
| --- | --- | --- |
| 0:00 | Open the empty workspace | Agents see separate reports while the service failure is shared |
| 0:30 | Replay 100 Cases | The timeline shows event timestamps and the concentrated outage burst |
| 1:00 | Open the investigation and expand evidence | Product, provider, availability family and time explain the proposal |
| 1:45 | Open a missing-code suggestion | Text similarity helps, but its score is not a probability; human review remains necessary |
| 2:15 | Confirm relevant links | Only reviewed, confirmed customers enter response work |
| 2:45 | Resolve the shared failure | Recovery and customer communication are distinct work states |
| 3:15 | Mark one customer responded | Multiple Cases from the same customer produce one response record per incident |
| 3:45 | Replay | Counts and completed work stay unchanged |
| 4:15 | Open Benchmarks | Show the 117-case holdout, 84.3% hybrid recall, and the missed slow incident |
| 4:45 | Explain one engineering decision | Transactional events, revision gates, tenant isolation or quarantined backup recovery |

Do not pretend an unrelated Case was incorrectly proposed if it was correctly excluded. Use the Case inbox to show declines and billing issues remaining individual work. If demonstrating rejection, clearly explain that it is the agent choosing to keep a suggested report separate, rather than claiming the fixture proves a false positive that did not occur.

For a longer technical walkthrough, confirm a link, submit a changed error/provider revision, and show that resolution is blocked until the new evidence is reviewed. Open its activity history. Explain why reviewed links are flagged rather than silently reassigned and why completed customer responses are never reopened.

## Interview discussion

**Why Java?** A typed domain and transactional persistence fit the workflow, and the service remains independent of the CRM UI. Salesforce's native UI still uses Apex and LWC. The decision does not require a paid language-model API.

**Why retain a structured baseline?** It provides an understandable comparison. TF-IDF is a transparent text comparator; the hybrid trades additional recall against explicit metadata boundaries. New failure families should be validated rather than blindly broadening similarity.

**What proves retry safety?** Stable event keys and database constraints supply the mechanism; interrupted-command, concurrency, restart and browser replay tests supply evidence. Avoid claiming distributed exactly-once delivery or unlimited scale.

**Why is the holdout useful?** It changes wording, products, providers and arrival patterns after settings are frozen. It exposes a slow-burst miss and incomplete missing-code recall. It remains synthetic data from the same team.

**What would you do next in a real deployment?** Validate representative redacted support Cases, confirm customer identity and retention policy, run restricted-user Salesforce tests, rehearse recovery and measure the expected load. The core implementation already includes authentication, tenancy, SQL persistence, revisions, late-arrival reconciliation and monitoring.

Keep resume claims tied to the current verification record. A complete working sequence, an honest missed scenario and a clear tradeoff are stronger than invented business savings or guaranteed hiring claims.
