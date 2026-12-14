# Salesforce console adapter

The package contains an Apex bridge, a Lightning console, three Case fields, an operator permission and mocked callout tests. Java owns investigations and customer response records; the adapter does not create Salesforce Incident or Task records, send customer messages or automatically close Cases.

**Deployment:** eight components installed in a free Developer Edition org on 15 December 2026; all five Apex tests passed. Native compilation and mocked calls are verified. The live callout attempt was blocked by this network refusing the Cloudflare tunnel's outbound port 7844, including a check outside the shell sandbox. Credential metadata passed a dry run; no live intake was claimed or secret provisioned. Temporary processes were stopped. The [live validation procedure](scripts/LIVE_VALIDATION.md) and credential templates are ready for a reachable authenticated HTTPS endpoint.

## Free setup

1. Use a [free Developer Edition org](https://developer.salesforce.com/signup). No paid inference or agent product is required.
2. Authenticate `sf org login web --alias casesignal-dev`. Verify this is your development org.
3. From this directory, validate first:

   ```powershell
   sf project deploy start --dry-run --source-dir force-app --target-org casesignal-dev --test-level RunSpecifiedTests --tests CaseSignalControllerTest
   ```

4. Install with the same command without `--dry-run`; assign `CaseSignal_Operator` with `sf org assign permset --name CaseSignal_Operator --target-org casesignal-dev`.
5. Run an **authenticated** Java workspace for this org. Use a separate tenant/data directory from the 100-case walkthrough. Issue an Agent service key from Administration, with the shortest useful expiry.
6. Configure a Custom External Credential with a Named Principal and an encrypted token parameter. Set the Authorization custom header to `Bearer <token>` using a credential merge formula. Configure a Named Credential named **CaseSignal** pointing at the service's HTTPS origin, with generated Authorization disabled and header formulas enabled. Grant the principal only to intended CaseSignal operators. Keep secrets in Salesforce's credential store, never in Apex, metadata source or git.
7. Configure the Java production origin to match that HTTPS endpoint. Salesforce cannot reach your laptop's localhost. A temporary authenticated tunnel is suitable for a development smoke test; it is not permanent hosting.
8. Add **CaseSignal Console** in Lightning App Builder to a Case record page. Add `CaseSignal_Product__c`, `CaseSignal_Error_Code__c` and `CaseSignal_Provider__c` to your development layout. The permission set grants read access, not general Case creation/editing; operators need existing Case permissions and sharing.

See the [Custom External Credential guide](https://help.salesforce.com/s/articleView?id=sf.nc_create_edit_custom_auth_ext_cred.htm&language=en_US&type=5) and [Named Credential metadata reference](https://developer.salesforce.com/docs/platform/api-metadata/references/meta-types/metadata-namedcredential.html) for credential configuration.

## Workflow

Create at least five synthetic Cases within 30 minutes with the same product/provider and PAY-503 or PAY-504. Give them meaningful subjects and no personal information. Add separate declines or promo issues as negatives. Distinct Contacts distinguish customers; repeated Contacts test response deduplication.

Submit Cases using **Submit this Case for detection**. Refresh, open the incident, inspect supporting evidence and revision numbers, and confirm or preserve individual work. Resolve only after recovery; use **Mark contacted** after the team actually responds. Submit the same Cases again and verify that completed work stays complete and no additional links or responses appear.

When a Case's grouping fields or text change, use **Submit Case update** with the current displayed revision and an explanation. Identity and creation time stay stable. Reviewed links may require acknowledgement or a revised decision; the console disables resolution until the evidence is reviewed. A stale confirmation returns a conflict rather than accepting unseen evidence.

The adapter uses ContactId, then AccountId, then Case Id for customer identity. Account fallback groups responses at account level; Case fallback cannot deduplicate unidentified customers across Cases. Establish your own contact policy before real rollout. Revisions preserve the service's original identity even when a CRM Contact changes later.

## Access boundary and limits

Every exposed method requires `CaseSignal_Operator`. Case queries use `WITH USER_MODE` and the class uses `with sharing`. Incident evidence and customer responses are filtered against accessible Salesforce Case IDs. Synthetic non-Salesforce identities are suppressed. Resolution requires access to every supporting Case; completing a customer response requires all its Cases to be accessible. Counts are rebuilt from visible links. The Apex bridge asserts the signed-in user ID in `X-CaseSignal-Actor`; the Java audit retains both service and delegated identity.

The dashboard pages investigations in groups of 20. The timeline deliberately displays only accessible Cases from the first 500 workspace records and warns when truncated; it never exposes workspace-wide timeline totals to restricted users. The customer queue is limited to the first 500 open response records. Use the Java console for complete paginated lists. These bounds keep callout and query usage inside a small development console's operating envelope, not an unlimited CRM deployment.

Named Principal access is a trusted integration boundary. Java cannot independently verify Salesforce sharing; Apex checks it before returning evidence or changing work. Test users with deliberately different sharing, object and field permissions in the intended org. Mocked tests and a system-administrator smoke test do not prove every production sharing configuration. Administrative merging remains in the Java console.

## Live acceptance checklist

Record successful authenticated intake, visible supporting Cases, negative exclusions, revision conflicts, confirmation, resolution, completion and replay. Distinguish this from the mocked Apex suite. Stop temporary tunnels and revoke temporary service credentials after testing. Keep the endpoint and secret provisioning outside tracked source. No permanent public Java service is provisioned by installing this package.
