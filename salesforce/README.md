# Salesforce development adapter

This source package adds an Apex bridge, a Lightning console, three Case metadata fields, an operator permission, and mocked Apex tests. The Java service remains the incident system of record. This adapter does not create Salesforce Incident records, Salesforce Tasks, outbound customer messages, or automatically close Cases. A deployment dry run passed in a free Developer Edition org on 14 December 2026: 8 components compiled and all 4 Apex tests passed. No metadata was installed; live connectivity remains a separate setup step.

## Free development setup

1. Create a [free Salesforce Developer Edition](https://developer.salesforce.com/signup). Complete signup and email verification yourself. No paid Models API or Agentforce feature is needed by this adapter.
2. Authenticate the CLI with `sf org login web --alias casesignal-dev`. Verify the org is your development org.
3. From this directory, validate first:
   ```powershell
   sf project deploy start --dry-run --source-dir force-app --target-org casesignal-dev --test-level RunSpecifiedTests --tests CaseSignalControllerTest
   ```
4. After validation passes, deploy with the same command without `--dry-run`, then assign `CaseSignal_Operator` using `sf org assign permset --name CaseSignal_Operator --target-org casesignal-dev`.
5. Create a Named Credential with API name **CaseSignal**, pointing at an HTTPS origin reachable from Salesforce. The Apex class appends `/api` to that origin. Grant the operator access to the credential's external credential principal. Credentials belong in Salesforce Setup, never source control.
6. The Java demo binds to loopback and is unauthenticated. Salesforce cannot call your laptop's `localhost`. Before making it reachable, put a TLS/authentication gateway in front of it, keep the Java port private, and configure the matching external credential. A publicly exposed unauthenticated tunnel is not a completed integration.
7. Add **CaseSignal Console** through Lightning App Builder to a Case record page or an app page. Add `CaseSignal_Product__c`, `CaseSignal_Error_Code__c`, and `CaseSignal_Provider__c` to your development Case layout.

## Development smoke test

Use a separate empty Java data directory for Salesforce development so synthetic IDs do not appear as Salesforce Cases. Create at least five development Cases for the same product/provider/error within the configured burst window. Give each Case a subject and populate the three metadata fields. Use distinct Contacts where customer-level follow-up should be distinct.

Open each Case and choose **Submit this Case for detection**. Refresh the console, open the incident, inspect the evidence, confirm accessible Case links, resolve the incident, and complete a customer follow-up. Submit the same Cases again and verify counts and completion are unchanged. Explicitly reject one unrelated Case. A record submission includes its subject and description; use synthetic development text without personal information.

The adapter uses ContactId, then AccountId, then Case Id as customer identity. Account fallback groups responses at account level, which may not match your business's contact-level notification policy. Case fallback cannot deduplicate separate Cases for an unidentified customer. Define a customer identity policy before real deployment.

## Access and current limits

Every exposed Apex method requires the operator custom permission. Case reads and link decisions use `WITH USER_MODE`; callers also need existing Case sharing access. The operator permission grants Case read and metadata field access, without bypassing sharing.

Incident and follow-up reads are service-wide for operators. The service is a single-workspace development demo, not a tenant-aware production CRM integration. Record-level visibility must be propagated to the service or filtered before any multi-user production rollout. Case updates are treated as conflicting replays rather than revisions; edit/retry semantics need a versioned intake contract in production.

The included Apex tests mock Named Credential callouts. Run them again in your selected org before installation. The verified dry run establishes compilation and the tested permission/callout paths; it does not establish actual network connectivity or production multi-user visibility. The local Java test suite does not validate Apex or LWC compilation.
