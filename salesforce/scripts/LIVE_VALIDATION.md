# Temporary live Salesforce → CaseSignal check

A test-only procedure for a free Developer Edition org. It is not hosting. Everything local goes under
the git-ignored `target/live-validation/`. The service key is generated in memory and sent to
Salesforce on stdin through the `sf` CLI's existing login. It is never printed or written to disk.

## Prerequisites

- `sf` CLI logged in to the Developer Edition org (`sf org login web --alias <alias>`). The adapter in
  `../force-app` must already be deployed.
- `target/live-validation/runtime.jar`: a copy of a current `target/casesignal.jar`.
- `target/live-validation/bin/cloudflared.exe` from the official
  [cloudflared releases](https://github.com/cloudflare/cloudflared/releases). Check its SHA-256 against
  the release digest.
- Outbound TCP port 7844 to the Cloudflare edge. Quick tunnels cannot connect without it.

## Steps

```powershell
python salesforce/scripts/live_validation.py validate-metadata --org <alias>   # dry run only
python salesforce/scripts/live_validation.py tunnel-start
python salesforce/scripts/live_validation.py java-start      # fresh workspace, production mode, no replay
python salesforce/scripts/live_validation.py deploy --org <alias>
python salesforce/scripts/live_validation.py provision --org <alias>
python salesforce/scripts/live_validation.py apex 01 --org <alias>   # DML only: 6 matching + 1 PAY-402 Case
python salesforce/scripts/live_validation.py apex 02 --org <alias>   # ingest (callouts only)
python salesforce/scripts/live_validation.py apex 03 --org <alias>   # dashboard / evidence / filtering
python salesforce/scripts/live_validation.py apex 04 --org <alias>   # confirm with expectedRevision
python salesforce/scripts/live_validation.py apex 05 --org <alias>   # resolve
python salesforce/scripts/live_validation.py apex 06 --org <alias>   # complete one customer follow-up
python salesforce/scripts/live_validation.py apex 07 --org <alias>   # replay: no duplicate, no reopen
python salesforce/scripts/live_validation.py java-check
python salesforce/scripts/live_validation.py cleanup --org <alias>
```

What the steps set up:

- `deploy` installs `../setup-templates/live-callout`:
  - External Credential `CaseSignalService` (Custom protocol, `Authorization: Bearer` header formula,
    named principal `ServicePrincipal`);
  - Named Credential `CaseSignal`;
  - permission set `CaseSignal_Live_Callout`, which grants only that principal.
  It then assigns `CaseSignal_Operator` and `CaseSignal_Live_Callout` to the CLI user.
- `provision` issues a 1-day AGENT key and stores it as the encrypted principal parameter `Token`
  through `/services/data/v64.0/named-credentials/credential`.
- `provision` also adds five non-Salesforce cases to Java, with well-formed but non-existent Case ids.
  Step 03 should not show that incident, which proves the record-access filter.

## Cleanup (always run)

`cleanup` does the following:

- revokes the Java key;
- deletes the Salesforce principal secret and redeploys the Named Credential with
  `calloutStatus=Disabled`;
- stops the Java and tunnel processes, checks that the public URL no longer answers, and deletes the
  local admin password.

Synthetic Cases (subject prefix `CSLIVE <run>`) stay in the org. Delete them in Setup if they are not
wanted.

## Notes

- The anonymous Apex steps call the controller directly. Its `AuraHandledException` cannot be thrown
  outside an Aura context, so any handled error shows up as `System.LimitException: Can only throw this
  exception type from VisualForce or Aura context`. Check `target/live-validation/logs/java.log` for
  the cause.
- `java-start` sets `CASESIGNAL_TRUSTED_PROXIES=127.0.0.1` because the tunnel connector is the
  loopback peer.
