# Free hosted Salesforce connection

The repository includes `render.yaml`, `Dockerfile.render` and `ops/render-start.sh` for a free Render web service backed by persistent PostgreSQL on Neon. Use a separate synthetic workspace for the portfolio. Hosting requires accounts owned by the project owner; no credential belongs in git.

## Provisioning

1. Create a Neon Free project near the Render service region. Use its direct PostgreSQL hostname, database and role. Store the password only in the hosting secret environment. The application uses the same database for identities and tenant events.
2. Build the JDBC URL as `jdbc:postgresql://HOST/DATABASE?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory`. Set `CASESIGNAL_DB_USER` and `CASESIGNAL_DB_PASSWORD` separately. The URL must contain no embedded password.
3. Initialize the first administrator once with the Java `bootstrap` command against that database, using an ephemeral `CASESIGNAL_BOOTSTRAP_PASSWORD` environment variable. Remove the password from the environment afterward. The deployed service does not auto-create or reset accounts on restart.
4. Deploy the repository on Render using its Free plan and `Dockerfile.render`. The Blueprint prompts for the three database environment variables. The start script uses Render's assigned HTTPS origin and port, enforces production authentication, and refuses SQLite. Local `/app/var` is temporary; all application and identity state stays in PostgreSQL.
5. Verify `/live`, `/ready`, anonymous API rejection, Secure cookies and authenticated access over the public HTTPS URL. Restart the service and verify persistence.
6. Issue a short-lived Agent key from CaseSignal Administration and store it as the encrypted Named Principal token in Salesforce. Deploy the credential templates with the hosted HTTPS origin. Run the synthetic intake, evidence, review, resolution, response and replay scripts as separate transactions.

## Free-plan behaviour

Render Free sleeps after inactivity. Before a presentation, open the hosted app and wait for readiness. A first call can take around a minute while it wakes; the Apex adapter allows up to 120 seconds per callout, within Salesforce's transaction callout budget. Refresh after an unavailable response. No keepalive automation is configured. The free plan is for demonstrations and has no uptime guarantee.

Neon Free has storage and compute quotas. Render's temporary free database is intentionally not used because it expires; the separate Neon database preserves state across application sleep and deployment. Keep both accounts on Free and review their current limits before changing plans. Never add a payment method or enable paid upgrades as part of this setup.

The credential has an expiry. Rotate it through CaseSignal and Salesforce before that date. Hosting a service does not eliminate credential lifecycle or the need for backups. Keep the endpoint authenticated and use only synthetic support records until a real-data rollout is approved.

References: [Render Free](https://render.com/docs/free), [Render Blueprints](https://render.com/docs/blueprint-spec), [Neon pricing](https://neon.com/pricing).
