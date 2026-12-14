#!/usr/bin/env python3
"""Temporary live Salesforce -> CaseSignal validation for a free Developer Edition org.

Everything this script creates locally lives under target/live-validation/ (git-ignored):
the runtime jar copy, a fresh synthetic workspace, logs, rendered metadata and a throwaway
admin password. The CaseSignal service key is created in memory, sent to Salesforce over the
authenticated CLI connection on stdin, and never printed or written to disk. Salesforce access
tokens are never read by this script; all org calls go through the `sf` CLI's stored login.

Steps (run in order, see salesforce/scripts/LIVE_VALIDATION.md):
  validate-metadata | tunnel-start | java-start | deploy | provision | apex <step> | java-check | cleanup
"""
import argparse, http.client, json, os, re, secrets, shutil, socket, subprocess, time, urllib.error, urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WORK = ROOT / "target" / "live-validation"
STATE = WORK / "state.json"
SECRET_DIR = WORK / "secrets"
TEMPLATES = ROOT / "salesforce" / "setup-templates" / "live-callout"
APEX = ROOT / "salesforce" / "scripts" / "apex"
API = "v64.0"
TENANT = "live"
KEY_LABEL = "salesforce-live-check"
DRY_RUN_ORIGIN = "https://casesignal-dry-run.invalid"
SF = shutil.which("sf") or shutil.which("sf.cmd") or "sf"


def state():
    return json.loads(STATE.read_text()) if STATE.exists() else {}


def save(s):
    WORK.mkdir(parents=True, exist_ok=True)
    STATE.write_text(json.dumps(s, indent=2))


def detached(cmd, log, env=None):
    flags = 0
    if os.name == "nt":
        flags = subprocess.DETACHED_PROCESS | subprocess.CREATE_NEW_PROCESS_GROUP
    out = open(log, "ab")
    return subprocess.Popen(cmd, stdout=out, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL,
                            env=env, creationflags=flags, cwd=str(WORK)).pid


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def sf(args, stdin=None, check=True):
    p = subprocess.run([SF, *args], input=stdin, capture_output=True, text=True, encoding="utf-8")
    if check and p.returncode != 0:
        try:
            msg = json.loads(p.stdout).get("message", "")
        except ValueError:
            msg = (p.stderr or p.stdout)[-400:]
        raise SystemExit(f"sf {' '.join(args[:2])} failed: {msg}")
    return p


# ---------------------------------------------------------------- local admin HTTP (loopback only)

class Admin:
    """Talks to the local Java process with the public Host/Origin; never prints credentials."""

    def __init__(self, s):
        self.port, self.host = s["port"], s["publicHost"]
        self.cookie = self.csrf = None

    def call(self, method, path, body=None, auth=True):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        h = {"Host": self.host, "Origin": "https://" + self.host, "Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            h["Content-Type"] = "application/json"
        if auth and self.cookie:
            h["Cookie"] = self.cookie
            if method != "GET":
                h["X-CSRF-Token"] = self.csrf
        c.request(method, path, body=data, headers=h)
        r = c.getresponse()
        raw = r.read().decode()
        return r.status, (json.loads(raw) if raw else {}), r.getheader("Set-Cookie") or ""

    def login(self):
        password = (SECRET_DIR / "admin-password").read_text().strip()
        st, body, cookie = self.call("POST", "/api/auth/login",
                                     {"tenant": TENANT, "username": "admin", "password": password}, auth=False)
        if st != 200 or not cookie:
            raise SystemExit(f"admin login failed: HTTP {st} {body.get('error')}")
        self.cookie = cookie.split(";", 1)[0]
        self.csrf = body["csrfToken"]
        return self


# ---------------------------------------------------------------- steps

def tunnel_start(_):
    s = state()
    if s.get("tunnelPid"):
        raise SystemExit("tunnel already recorded; run cleanup first")
    port = free_port()
    log = WORK / "logs" / "tunnel.log"
    log.parent.mkdir(parents=True, exist_ok=True)
    start = log.stat().st_size if log.exists() else 0
    exe = WORK / "bin" / "cloudflared.exe"
    # http2 avoids UDP; both protocols still need outbound port 7844 to the Cloudflare edge.
    pid = detached([str(exe), "tunnel", "--no-autoupdate", "--protocol", "http2", "--url", f"http://127.0.0.1:{port}"], log)
    host, connected = None, False
    for _ in range(90):
        time.sleep(1)
        text = log.read_bytes()[start:].decode(errors="ignore")
        m = re.search(r"https://([a-z0-9-]+\.trycloudflare\.com)", text)
        host = host or (m.group(1) if m else None)
        connected = "Registered tunnel connection" in text
        if host and connected:
            break
    save({**s, "tunnelPid": pid, "port": port, "publicHost": host})
    if not host or not connected:
        raise SystemExit("tunnel not connected to the Cloudflare edge (see logs/tunnel.log); run cleanup")
    print(f"tunnel connected: local port {port}; public host kept in ignored state only")


def java_start(_):
    s = state()
    if not s.get("publicHost"):
        raise SystemExit("run tunnel-start first")
    ws = WORK / ("ws-" + time.strftime("%Y%m%d%H%M%S"))
    ws.mkdir(parents=True)
    SECRET_DIR.mkdir(parents=True, exist_ok=True)
    password = secrets.token_urlsafe(24)
    (SECRET_DIR / "admin-password").write_text(password)
    jar = WORK / "runtime.jar"
    env = {**os.environ, "CASESIGNAL_BOOTSTRAP_PASSWORD": password}
    p = subprocess.run(["java", "-jar", str(jar), "bootstrap", "--data", str(ws), "--tenant", TENANT,
                        "--username", "admin"], env=env, capture_output=True, text=True)
    if p.returncode != 0:
        raise SystemExit("bootstrap failed: " + p.stderr[-300:])
    env = {k: v for k, v in os.environ.items() if not k.startswith("CASESIGNAL_")}
    env.update({"CASESIGNAL_PRODUCTION": "true", "CASESIGNAL_SECURE_COOKIES": "true",
                "CASESIGNAL_ENABLE_REPLAY": "false", "CASESIGNAL_ALLOWED_ORIGINS": "https://" + s["publicHost"],
                "CASESIGNAL_TRUSTED_PROXIES": "127.0.0.1"})
    pid = detached(["java", "-jar", str(jar), "serve", "--data", str(ws), "--host", "127.0.0.1",
                    "--port", str(s["port"]), "--production", "true"], WORK / "logs" / "java.log", env)
    save({**s, "javaPid": pid, "workspace": str(ws)})
    admin = Admin(state())
    for _ in range(60):
        time.sleep(1)
        try:
            if admin.call("GET", "/live", auth=False)[0] == 200:
                break
        except OSError:
            pass
    else:
        raise SystemExit("java did not become live (see logs/java.log)")
    print("java live on loopback (production mode, secure cookies, replay disabled)")
    public_checks()


def public_checks():
    s = state()
    base = "https://" + s["publicHost"]
    results = {}
    for name, path in (("live", "/live"), ("unauthenticatedApi", "/api/overview"), ("metrics", "/metrics")):
        for _ in range(30):
            try:
                req = urllib.request.Request(base + path, headers={"User-Agent": "casesignal-live-check"})
                results[name] = urllib.request.urlopen(req, timeout=15).status
                break
            except urllib.error.HTTPError as e:
                results[name] = e.code
                break
            except Exception as e:
                results[name] = type(e).__name__
                time.sleep(2)
    print("public HTTPS checks:", results)
    return results


def render(status, origin=None):
    s = state()
    out = WORK / "sfpkg"
    if out.exists():
        shutil.rmtree(out)
    shutil.copytree(TEMPLATES, out)
    nc = out / "force-app/main/default/namedCredentials/CaseSignal.namedCredential-meta.xml"
    nc.write_text(nc.read_text().replace("__CASESIGNAL_ORIGIN__", origin or "https://" + s["publicHost"])
                  .replace("__CALLOUT_STATUS__", status))
    return out


def deploy(a, status="Enabled", dry_only=False, origin=None):
    out = render(status, origin)
    base = ["project", "deploy", "start", "--source-dir", str(out / "force-app"), "--target-org", a.org, "--json", "--wait", "10"]
    for dry in ((True,) if dry_only else (True, False)):
        p = subprocess.run([SF, *base, *(["--dry-run"] if dry else [])], capture_output=True, text=True,
                           cwd=str(out), encoding="utf-8")
        r = json.loads(p.stdout or "{}")
        res = r.get("result") or {}
        files = res.get("files") or []
        print(("dry-run" if dry else "deploy"), "status:", res.get("status") or r.get("name"),
              "components:", sorted({f.get("type", "") + ":" + f.get("state", "") for f in files}))
        if p.returncode != 0:
            for f in files:
                if f.get("state") == "Failed":
                    print("  failed:", f.get("type"), f.get("fullName"), f.get("error"))
            raise SystemExit("deploy failed: " + str(r.get("message", ""))[:400])
    if dry_only:
        return
    for permset in ("CaseSignal_Operator", "CaseSignal_Live_Callout"):
        p = sf(["org", "assign", "permset", "--name", permset, "--target-org", a.org, "--json"], check=False)
        r = json.loads(p.stdout or "{}")
        failures = (r.get("result") or {}).get("failures") or []
        ok = p.returncode == 0 or all("Duplicate" in json.dumps(f) for f in failures)
        print("assign", permset, "ok" if ok else "FAILED " + json.dumps(failures)[:200])


def credential_request(org, method, body=None):
    path = f"services/data/{API}/named-credentials/credential"
    if method in ("GET", "DELETE"):
        path += "?externalCredential=CaseSignalService&principalName=ServicePrincipal&principalType=NamedPrincipal"
    args = ["api", "request", "rest", path, "--method", method, "--target-org", org]
    if body is not None:
        args += ["--body", "-", "--header", "Content-Type:application/json"]
    p = sf(args, stdin=json.dumps(body) if body is not None else None, check=False)
    text = p.stdout.strip()
    try:
        parsed = json.loads(text) if text else {}
    except ValueError:
        parsed = {}
    code = None
    if isinstance(parsed, list) and parsed and isinstance(parsed[0], dict):
        code = parsed[0].get("errorCode")
    elif isinstance(parsed, dict):
        code = parsed.get("errorCode")
    return p.returncode, code, parsed


def provision(a):
    admin = Admin(state()).login()
    st, body, _ = admin.call("POST", "/api/admin/keys", {"label": KEY_LABEL, "role": "AGENT", "days": 1})
    if st != 200:
        raise SystemExit(f"key issue failed: HTTP {st} {body.get('error')}")
    token, key_id = body.pop("token"), body["keyId"]
    save({**state(), "keyId": key_id})
    print("issued service key: role", body["role"], "expiresAt set:", bool(body["expiresAt"]))
    payload = {"externalCredential": "CaseSignalService", "principalName": "ServicePrincipal",
               "principalType": "NamedPrincipal", "authenticationProtocol": "Custom",
               "credentials": {"Token": {"value": token, "encrypted": True}}}
    rc, code, _ = credential_request(a.org, "POST", payload)
    if rc != 0:
        rc, code, _ = credential_request(a.org, "PUT", payload)
    del token, payload
    print("stored principal secret in Salesforce:", "ok" if rc == 0 else f"FAILED ({code})")
    rc, code, parsed = credential_request(a.org, "GET")
    params = sorted((parsed.get("credentials") or {}).keys()) if isinstance(parsed, dict) else []
    print("credential readback:", "ok" if rc == 0 else f"FAILED ({code})", "parameters:", params)
    # Synthetic, non-Salesforce cases for the access-filter check: well-formed but non-existent Case ids.
    now = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    cases = [{"caseId": f"500LIVEFILTER0{i}", "customerId": f"filter-{i}", "product": "Filter-Check",
              "errorCode": "FLT-500", "provider": "filter-provider", "subject": "Synthetic filter check",
              "description": "", "createdAt": now, "channel": "synthetic"} for i in range(1, 6)]
    st, body, _ = admin.call("POST", "/api/cases", {"cases": cases})
    print("filter-check synthetic ingest:", st, {k: body.get(k) for k in ("ingested", "newIncidents")})


def apex(a):
    s = state()
    run = s.setdefault("run", time.strftime("%Y%m%d%H%M%S"))
    save(s)
    files = sorted(APEX.glob(a.step + "_*.apex")) if a.step.isdigit() else [APEX / a.step]
    if len(files) != 1 or not files[0].exists():
        raise SystemExit("choose one step: " + ", ".join(p.name for p in sorted(APEX.glob("0*.apex"))))
    src = files[0].read_text().replace("__COMMON__", (APEX / "_common.apex").read_text()).replace("__RUN__", run)
    out = WORK / "apex" / files[0].name
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(src)
    p = sf(["apex", "run", "--file", str(out), "--target-org", a.org, "--json"], check=False)
    raw = json.loads(p.stdout or "{}")
    r = raw.get("result") or raw.get("data") or {}
    print(files[0].name, "compiled:", r.get("compiled"), "success:", r.get("success"))
    if r.get("compileProblem"):
        print("  compile problem:", r.get("compileProblem"), "line", r.get("line"))
    if r.get("exceptionMessage"):
        print("  exception:", r.get("exceptionMessage")[:300])
    for line in (r.get("logs") or "").splitlines():
        if "|USER_DEBUG|" in line and "CSLIVE|" in line:
            print("  " + line[line.index("CSLIVE|"):])


def java_check(_):
    admin = Admin(state()).login()
    _, inc, _ = admin.call("GET", "/api/incidents?limit=500")
    _, fu, _ = admin.call("GET", "/api/followups?limit=500")
    _, au, _ = admin.call("GET", "/api/audit?limit=500")
    statuses, fstat, actors = {}, {}, {}
    for i in inc.get("incidents", []):
        statuses[i["status"]] = statuses.get(i["status"], 0) + 1
    for f in fu.get("followUps", []):
        fstat[f["status"]] = fstat.get(f["status"], 0) + 1
    for e in au.get("events", []):
        actor = e.get("actor") or ""
        kind = ("service-delegated" if "/" in actor else "service") if actor.startswith("service:") else (actor.split(":")[0] or "none")
        actors[kind] = actors.get(kind, 0) + 1
    print("java incidents:", inc.get("total"), statuses, "| follow-ups:", fstat, "| audit actors:", actors)


def cleanup(a):
    s = state()
    if s.get("javaPid") and s.get("keyId"):
        try:
            st, _, _ = Admin(s).login().call("DELETE", "/api/admin/keys/" + s["keyId"])
            print("revoke service key in Java: HTTP", st)
        except Exception as e:
            print("revoke service key in Java skipped:", type(e).__name__)
    if a.org:
        rc, code, _ = credential_request(a.org, "DELETE")
        print("delete Salesforce principal secret:", "ok" if rc == 0 else f"not deleted ({code})")
        rc, code, _ = credential_request(a.org, "GET")
        print("credential readback after delete:", "absent" if rc != 0 else "still present")
        if s.get("publicHost"):
            deploy(a, status="Disabled")
    for key in ("javaPid", "tunnelPid"):
        if s.get(key):
            subprocess.run(["taskkill", "/PID", str(s[key]), "/T", "/F"], capture_output=True)
            print("stopped", key)
    if s.get("publicHost"):
        try:
            urllib.request.urlopen("https://" + s["publicHost"] + "/live", timeout=10)
            print("public endpoint: STILL ANSWERING")
        except Exception as e:
            print("public endpoint after stop:", getattr(e, "code", type(e).__name__))
    if SECRET_DIR.exists():
        shutil.rmtree(SECRET_DIR)
        print("removed local admin password")
    save({k: v for k, v in s.items() if k == "run"})


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("command", choices=["validate-metadata", "tunnel-start", "java-start", "deploy", "provision",
                                        "apex", "java-check", "public-check", "cleanup"])
    ap.add_argument("step", nargs="?", default="")
    ap.add_argument("--org", default=None, help="sf CLI alias of a Developer Edition org")
    a = ap.parse_args()
    if a.command in ("validate-metadata", "deploy", "provision", "apex") and not a.org:
        raise SystemExit("--org is required")
    {"validate-metadata": lambda x: deploy(x, dry_only=True, origin=DRY_RUN_ORIGIN),
     "tunnel-start": tunnel_start, "java-start": java_start, "deploy": deploy, "provision": provision,
     "apex": apex, "java-check": java_check, "public-check": lambda _: public_checks(),
     "cleanup": cleanup}[a.command](a)


if __name__ == "__main__":
    main()
