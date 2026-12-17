#!/usr/bin/env python3
"""Configure and verify the persistent hosted CaseSignal adapter without logging credentials."""
import argparse
import http.cookiejar
import html
import importlib.util
import json
import os
from pathlib import Path
import re
import time
import urllib.error
import urllib.parse
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
WORK = ROOT / "target" / "hosted-validation"
spec = importlib.util.spec_from_file_location("live_validation", Path(__file__).with_name("live_validation.py"))
live = importlib.util.module_from_spec(spec)
spec.loader.exec_module(live)
live.WORK = WORK
live.STATE = WORK / "state.json"
KEY_LABEL = "salesforce-hosted"


class HostedAdmin:
    def __init__(self):
        path = os.environ.get("CASESIGNAL_HOSTED_ADMIN_FILE")
        if not path:
            raise SystemExit("Set CASESIGNAL_HOSTED_ADMIN_FILE to a private administrator credential file outside the repository")
        self.settings = json.loads(Path(path).read_text())
        self.origin = self.settings["origin"].rstrip("/")
        url = urllib.parse.urlparse(self.origin)
        if url.scheme != "https" or not url.hostname or url.username or url.path or url.query or url.fragment:
            raise SystemExit("Hosted origin must be HTTPS without embedded credentials")
        self.jar = http.cookiejar.CookieJar()
        self.client = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.jar))
        self.csrf = None

    def call(self, method, path, body=None, auth=True):
        headers = {"Accept": "application/json", "Origin": self.origin}
        if body is not None:
            headers["Content-Type"] = "application/json"
        if auth and method != "GET":
            headers["X-CSRF-Token"] = self.csrf or ""
        request = urllib.request.Request(self.origin + path, data=None if body is None else json.dumps(body).encode(), headers=headers, method=method)
        try:
            with self.client.open(request, timeout=120) as response:
                raw = response.read()
                return response.status, json.loads(raw) if raw else {}, response.headers.get("Set-Cookie", "")
        except urllib.error.HTTPError as error:
            raw = error.read()
            try:
                payload = json.loads(raw)
            except ValueError:
                payload = {"error": "unexpected_http_response"}
            return error.code, payload, ""

    def login(self):
        status, result, cookie = self.call("POST", "/api/auth/login", {"tenant": self.settings["tenant"], "username": self.settings["username"], "password": self.settings["password"]}, auth=False)
        if status != 200:
            raise SystemExit(f"Hosted administrator login failed: HTTP {status}, {result.get('error')}")
        if not all(flag in cookie for flag in ("HttpOnly", "Secure", "SameSite=Strict")):
            raise SystemExit("Hosted session cookie policy failed")
        self.csrf = result["csrfToken"]
        return self


def check_public(admin):
    results = {}
    for path, expected in (("/live", 200), ("/ready", 200), ("/api/overview", 401), ("/metrics", 401)):
        status, _, _ = HostedAdmin().call("GET", path, auth=False)
        results[path] = status
        if status != expected:
            raise SystemExit(f"Public access check failed for {path}: {status}")
    status, overview, _ = admin.call("GET", "/api/overview")
    if status != 200:
        raise SystemExit("Authenticated overview failed")
    print("HTTPS checks:", results, "| authenticated overview:", status)
    return overview


def configure(args):
    admin = HostedAdmin().login()
    check_public(admin)
    state = live.state()
    state.update({"publicHost": urllib.parse.urlparse(admin.origin).netloc, "run": state.get("run", time.strftime("%Y%m%d%H%M%S", time.gmtime())), "origin": admin.origin})
    live.save(state)
    live.deploy(args)


def provision(args):
    admin = HostedAdmin().login()
    status, result, _ = admin.call("POST", "/api/admin/keys", {"label": KEY_LABEL, "role": "AGENT", "days": 90})
    if status != 200:
        raise SystemExit(f"Service key creation failed: HTTP {status}")
    token = result.pop("token")
    payload = {"externalCredential": "CaseSignalService", "principalName": "ServicePrincipal", "principalType": "NamedPrincipal", "authenticationProtocol": "Custom", "credentials": {"Token": {"value": token, "encrypted": True}}}
    code, error, _ = live.credential_request(args.org, "POST", payload)
    if code != 0:
        code, error, _ = live.credential_request(args.org, "PUT", payload)
    del payload, token
    if code != 0:
        admin.call("DELETE", "/api/admin/keys/" + result["keyId"])
        raise SystemExit(f"Salesforce credential provisioning failed: {error or 'request rejected'}; newly issued service key revoked")
    live.save({**live.state(), "keyId": result["keyId"], "keyExpiresAt": result["expiresAt"]})
    print("Agent service credential encrypted in Salesforce; expiry:", time.strftime("%Y-%m-%d", time.gmtime(result["expiresAt"] / 1000)))


def run_step(args):
    state = live.state()
    if not re.fullmatch(r"[0-9]{14}", state.get("run", "")):
        raise SystemExit("Run configure first to initialize a valid synthetic run ID")
    if args.step == "01" and "01" in state.get("passedSteps", []):
        print("Synthetic Cases already created for this run; skipping duplicate creation")
        return
    if args.step == "01":
        query="SELECT count() FROM Case WHERE Subject LIKE 'CSLIVE " + state["run"] + " %'"
        response=live.sf(["data","query","--query",query,"--target-org",args.org,"--json"])
        count=json.loads(response.stdout)["result"]["totalSize"]
        if count:
            if count != 7:
                raise SystemExit("Existing run has an unexpected Case count; refusing duplicate creation")
            state["passedSteps"]=sorted(set(state.get("passedSteps",[])+["01"]))
            state.setdefault("results",{})["01"]=["CSLIVE|created|7 (verified existing run)"]
            live.save(state)
            print("CSLIVE|created|7 (verified existing run; no duplicate creation)")
            return
    files = list(live.APEX.glob(args.step + "_*.apex"))
    if len(files) != 1:
        raise SystemExit("Choose a step from 01 to 07")
    source = files[0].read_text().replace("__COMMON__", (live.APEX / "_common.apex").read_text()).replace("__RUN__", state["run"])
    output = WORK / "apex" / files[0].name
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(source)
    response = live.sf(["apex", "run", "--file", str(output), "--target-org", args.org, "--json"], check=False)
    result = json.loads(response.stdout or "{}").get("result") or {}
    if not result.get("compiled") or not result.get("success"):
        print("Apex result:", {k: result.get(k) for k in ("compiled", "success", "compileProblem", "exceptionMessage", "line")})
        raise SystemExit("Live Salesforce step failed")
    decoded_logs=html.unescape(result.get("logs", ""))
    lines = [line[line.index("CSLIVE|"):] for line in decoded_logs.splitlines() if "|USER_DEBUG|" in line and "CSLIVE|" in line]
    print("\n".join(lines))
    expected = {"01": ["CSLIVE|created|7"], "02": ["ingested=7", "newIncidents=1"], "03": ["runMatching=6", "unrelatedLinked=false", "withEvidence=6"], "04": ["confirmedNow=6"], "05": ["status=RESOLVED", "followUps=6"], "06": ["status=DONE", "completedByIsSet=true"], "07": ["duplicates=7", "ingested=0", "conflicts=0", "newIncidents=0", "newSuggestions=0", "newFollowUps=0", "status=RESOLVED", "runOpenFollowUps=5"]}
    if args.step=="02" and "duplicates=7" in "\n".join(lines):
        expected["02"]=["duplicates=7","ingested=0","newIncidents=0","newSuggestions=0"]
    for phrase in expected[args.step]:
        if phrase not in "\n".join(lines):
            raise SystemExit("Live outcome missing: " + phrase)
    state["passedSteps"] = sorted(set(state.get("passedSteps", []) + [args.step]))
    state.setdefault("results", {})[args.step] = lines
    live.save(state)


def verify(args):
    admin = HostedAdmin().login()
    overview = check_public(admin)
    status, events, _ = admin.call("GET", "/api/audit?limit=500")
    delegated = sum(str(event.get("actor", "")).startswith("service:") and "/" in str(event.get("actor", "")) for event in events.get("events", []))
    if status != 200 or delegated < 6:
        raise SystemExit("Delegated Salesforce actors were not preserved")
    print("Hosted overview:", overview, "| delegated Salesforce audit events:", delegated)
    live.save({**live.state(), "verifiedOverview": overview, "delegatedAuditEvents": delegated})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["configure", "provision", "step", "verify"])
    parser.add_argument("step", nargs="?", default="")
    parser.add_argument("--org", default="casesignal-dev")
    args = parser.parse_args()
    {"configure": configure, "provision": provision, "step": run_step, "verify": verify}[args.command](args)


if __name__ == "__main__":
    main()
