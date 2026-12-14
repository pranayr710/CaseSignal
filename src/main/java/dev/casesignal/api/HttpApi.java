package dev.casesignal.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.casesignal.data.Dataset;
import dev.casesignal.detect.Detector;
import dev.casesignal.detect.DetectorConfig;
import dev.casesignal.engine.CaseSignalEngine;
import dev.casesignal.engine.EngineException;
import dev.casesignal.eval.Evaluator;
import dev.casesignal.json.Json;
import dev.casesignal.json.JsonException;
import dev.casesignal.model.CaseLink;
import dev.casesignal.model.FollowUp;
import dev.casesignal.model.SupportCase;
import dev.casesignal.security.*;
import dev.casesignal.ops.Metrics;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JSON REST API from the contract plus the static demo console. Defaults to loopback only.
 * POSTs must be {@code application/json}: browsers cannot send that cross-origin without a
 * CORS preflight, which this server never approves, so other sites cannot drive it. The Host
 * header is checked on loopback binds to block DNS rebinding.
 */
public final class HttpApi {
    static {
        System.setProperty("sun.net.httpserver.maxReqTime",System.getProperty("sun.net.httpserver.maxReqTime","15"));
        System.setProperty("sun.net.httpserver.maxRspTime",System.getProperty("sun.net.httpserver.maxRspTime","30"));
        System.setProperty("jdk.httpserver.maxConnections",System.getProperty("jdk.httpserver.maxConnections","256"));
    }
    private static final Logger LOG = Logger.getLogger(HttpApi.class.getName());
    private static final int MAX_BODY = 1 << 20;
    private static final int MAX_BATCH = 1000;
    private static final Pattern LINK = Pattern.compile("/api/incidents/([^/]+)/links/([^/]+)/(confirm|reject)");
    private static final Pattern RESOLVE = Pattern.compile("/api/incidents/([^/]+)/resolve");
    private static final Pattern INCIDENT = Pattern.compile("/api/incidents/([^/]+)");
    private static final Pattern FOLLOWUP_DONE = Pattern.compile("/api/followups/([^/]+)/complete");
    private static final Map<String, String> STATIC = Map.of(
            "/", "static/index.html",
            "/index.html", "static/index.html",
            "/app.js", "static/app.js",
            "/app.css", "static/app.css");

    private final CaseSignalEngine engine;
    private final TenantRegistry registry;
    private final AuthService auth;
    private final boolean allowReplay;
    private final Metrics metrics = new Metrics();
    private final Dataset dataset;
    private volatile Object evaluationCache;
    private final String host;
    private final HttpServer server;
    private final ExecutorService pool = new ThreadPoolExecutor(8, 8, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(128), new ThreadPoolExecutor.AbortPolicy());

    public HttpApi(CaseSignalEngine engine, Dataset dataset, String host, int port) throws IOException {
        this(engine, null, null, dataset, host, port, true);
    }

    public HttpApi(TenantRegistry registry, AuthService auth, Dataset dataset, String host, int port,
                   boolean allowReplay) throws IOException {
        this(null, registry, auth, dataset, host, port, allowReplay);
    }

    private HttpApi(CaseSignalEngine engine, TenantRegistry registry, AuthService auth, Dataset dataset,
                    String host, int port, boolean allowReplay) throws IOException {
        this.engine = engine;
        this.registry = registry; this.auth = auth; this.allowReplay = allowReplay;
        this.dataset = dataset;
        this.host = host;
        server = HttpServer.create(new InetSocketAddress(host, port), 128);
        if (auth != null) auth.bindLocalPort(server.getAddress().getPort());
        server.setExecutor(pool);
        server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
        pool.shutdownNow();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange ex) throws IOException {
        long started = System.nanoTime();
        String requestId = java.util.UUID.randomUUID().toString();
        ex.getResponseHeaders().set("X-Request-ID", requestId);
        int status = 200;
        String path = ex.getRequestURI().getRawPath();
        try (ex) {
            try {
                if (auth != null) { auth.validateHost(ex); auth.rateLimit(ex, false); }
                if (!hostAllowed(ex)) {
                    status = 403;
                    send(ex, 403, error("forbidden_host", "unexpected Host header"));
                    return;
                }
                if (path.equals("/live") && ex.getRequestMethod().equals("GET")) { send(ex, 200, Map.of("status", "ok")); return; }
                if (path.equals("/ready") && ex.getRequestMethod().equals("GET")) {
                    boolean ready = auth == null || (auth.store().ready() && registry.ready()); status = ready ? 200 : 503;
                    send(ex, status, Map.of("status", ready ? "ready" : "unavailable")); return;
                }
                if (auth != null && path.equals("/api/auth/login") && ex.getRequestMethod().equals("POST")) {
                    Map<String,Object> input = body(ex);
                    AuthStore.Session session = auth.login(ex, str(input,"tenant"), str(input,"username"), str(input,"password"));
                    send(ex, 200, Map.of("principal",session.principal().toJson(),"csrfToken",session.csrfToken(),"expiresAt",session.expiresAt(),"replayEnabled",allowReplay)); return;
                }
                if (path.equals("/metrics")) {
                    if (auth != null && !auth.authenticate(ex).principal().role().canRead()) throw AuthException.forbidden();
                    sendText(ex, 200, metrics.prometheus(), "text/plain; version=0.0.4; charset=utf-8"); return;
                }
                if (path.startsWith("/api/")) {
                    AuthService.Identity identity = auth == null ? null : auth.authenticate(ex);
                    if (identity != null && !ex.getRequestMethod().equals("GET")) auth.validateMutation(ex, identity);
                    CaseSignalEngine selected = identity == null ? engine : registry.engine(identity.principal().tenantId());
                    send(ex, 200, route(ex, path, selected, identity));
                } else {
                    status = serveStatic(ex, path);
                }
            } catch (AuthException e) {
                status = e.status; send(ex, status, error(e.code,e.getMessage()));
            } catch (EngineException e) {
                status = e.status; send(ex, e.status, error(e.code, e.getMessage()));
            } catch (JsonException | IllegalArgumentException e) {
                status = 400;
                send(ex, 400, error("bad_request", e.getMessage()));
            } catch (RuntimeException e) {
                status = 500;
                LOG.log(Level.SEVERE, "request failed: " + requestId + " route=" + Metrics.route(path), e);
                send(ex, 500, error("internal", "internal error"));
            }
        } finally {
            long elapsed = System.nanoTime() - started;
            metrics.record(ex.getRequestMethod(), path, status, elapsed);
            LOG.info(Json.write(Map.of("event","http_request","requestId",requestId,"method",ex.getRequestMethod(),
                    "route",Metrics.route(path),"status",status,"durationMs",Math.round(elapsed / 1_000_000.0))));
        }
    }

    private boolean hostAllowed(HttpExchange ex) {
        if (auth != null) return true;
        String bound = host.toLowerCase(Locale.ROOT);
        boolean loopback = bound.equals("127.0.0.1") || bound.equals("localhost") || bound.equals("::1");
        if (!loopback) return true;
        String h = ex.getRequestHeaders().getFirst("Host");
        if (h == null) return false;
        h = h.toLowerCase(Locale.ROOT).replaceFirst(":\\d+$", "");
        return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("[::1]");
    }

    private Object route(HttpExchange ex, String path, CaseSignalEngine engine, AuthService.Identity identity) throws IOException {
        String method = ex.getRequestMethod();
        Principal principal = identity == null ? null : identity.principal();
        if (path.equals("/api/auth/me") && method.equals("GET")) {
            return principal == null ? Map.of("demo",true,"replayEnabled",true,"principal",Map.of("tenantId","demo","username","demo-agent","role","ADMIN"),"csrfToken","")
                    : Map.of("demo",false,"principal",principal.toJson(),"csrfToken",identity.csrfToken() == null ? "" : identity.csrfToken(),"replayEnabled",allowReplay);
        }
        if (path.startsWith("/api/admin/")) return administration(ex, path, identity);
        if (path.equals("/api/auth/logout") && method.equals("POST")) { auth.logout(ex, identity); return Map.of("status","signed_out"); }
        if (path.equals("/api/auth/password") && method.equals("POST")) {
            if (principal == null || principal.service()) throw AuthException.forbidden();
            auth.rateLimit(ex,true);
            Map<String,Object> data = body(ex); auth.store().changePassword(principal,str(data,"currentPassword"),str(data,"password"));
            auth.logout(ex,identity); return Map.of("status","password_changed");
        }
        Matcher m;
        if (method.equals("GET")) {
            if (principal != null && !principal.role().canRead()) throw AuthException.forbidden();
            switch (path) {
                case "/api/overview" -> {
                    return engine.read(() -> Map.of("cases",engine.cases().size(),"incidents",engine.incidents().size(),
                            "openIncidents",engine.incidents().stream().filter(i -> i.status==dev.casesignal.model.Incident.Status.OPEN).count(),
                            "awaitingReview",engine.incidents().stream().flatMap(i -> i.links.values().stream()).filter(l -> l.needsReview || l.status==CaseLink.Status.SUGGESTED).map(l -> l.caseId).distinct().count(),
                            "openFollowUps",engine.followUps(FollowUp.Status.OPEN).size()));
                }
                case "/api/health" -> {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("status", "ok");
                    r.put("events", engine.eventCount());
                    r.put("detector", engine.detectorName());
                    return r;
                }
                case "/api/cases" -> {
                    List<SupportCase> all = engine.cases(); String search = query(ex).getOrDefault("q", "").toLowerCase(Locale.ROOT);
                    if (search.length() > 100) throw EngineException.badRequest("Search exceeds 100 characters");
                    List<Object> rows = all.stream().filter(c -> (c.caseId()+" "+c.customerId()+" "+c.product()+" "+c.subject()).toLowerCase(Locale.ROOT).contains(search))
                            .map(c -> (Object) caseJson(engine,c)).toList();
                    return page(ex,"cases",rows);
                }
                case "/api/timeline" -> {
                    int bucket = intParam(ex, "bucketMinutes", 5, 1, 240);
                    return engine.read(() -> Views.timeline(engine, bucket));
                }
                case "/api/incidents" -> {
                    String state = query(ex).get("status");
                    return engine.read(() -> page(ex,"incidents", engine.incidents().stream().filter(i -> state == null || i.status.name().equals(state))
                            .map(i -> (Object) Views.summary(i)).toList()));
                }
                case "/api/followups" -> {
                    String s = query(ex).get("status");
                    FollowUp.Status st = s == null || s.isEmpty() ? null : FollowUp.Status.valueOf(s.toUpperCase(Locale.ROOT));
                    return engine.read(() -> page(ex,"followUps", engine.followUps(st).stream().map(f -> (Object)Views.followUp(f)).toList()));
                }
                case "/api/evaluation" -> {
                    return evaluation();
                }
                case "/api/audit" -> { return audit(engine,query(ex).get("incidentId"),query(ex).get("caseId"),intParam(ex,"limit",100,1,500)); }
                default -> {
                    if (path.matches("/api/followups/[^/]+")) {
                        String id=decode(path.substring("/api/followups/".length()));
                        return engine.read(() -> Views.followUp(engine.followUps(null).stream().filter(f -> f.followUpId.equals(id)).findFirst().orElseThrow(() -> EngineException.notFound("follow-up "+id))));
                    }
                    if (path.matches("/api/cases/[^/]+")) {
                        String caseId = decode(path.substring("/api/cases/".length()));
                        return caseJson(engine,engine.findCase(caseId).orElseThrow(() -> EngineException.notFound("case " + caseId)));
                    }
                    if ((m = INCIDENT.matcher(path)).matches()) {
                        String id = decode(m.group(1));
                        return engine.read(() -> Views.detail(engine, engine.incident(id)));
                    }
                    throw EngineException.notFound("route " + path);
                }
            }
        }
        if (!method.equals("POST")) throw new EngineException(405, "method_not_allowed", method + " not allowed");
        Map<String, Object> body = body(ex);
        if (path.equals("/api/cases")) {
            if (principal != null && !principal.role().canIngest()) throw AuthException.forbidden();
            return ingest(engine,body);
        }
        if (principal != null && !principal.role().canOperate()) throw AuthException.forbidden();
        String actor = actor(ex,principal,body);
        if (path.equals("/api/replay")) {
            if (!allowReplay || (principal != null && !principal.role().canAdminister())) throw AuthException.forbidden();
            return engine.ingest(dataset.cases()).toJson();
        }
        if (path.matches("/api/cases/[^/]+/revisions")) {
            String caseId = decode(path.split("/")[3]);
            if (!(body.get("case") instanceof Map<?,?> raw)) throw EngineException.badRequest("Provide the replacement case");
            @SuppressWarnings("unchecked") SupportCase replacement = SupportCase.fromJson((Map<String,Object>)raw);
            if (!caseId.equals(replacement.caseId())) throw EngineException.badRequest("Case identifier mismatch");
            CaseSignalEngine.RevisionResult result = engine.revise(replacement, integer(body,"expectedRevision"),actor,str(body,"note"));
            return Map.of("case",result.current().toJson(),"revision",result.revision(),"changedFields",result.changedFields(),"withdrawnFrom",result.withdrawnFrom(),"flaggedIn",result.flaggedIn(),"newSuggestions",result.newSuggestions());
        }
        if (path.matches("/api/incidents/[^/]+/merge")) {
            if (principal != null && !principal.role().canAdminister()) throw AuthException.forbidden();
            return engine.read(() -> Views.detail(engine,engine.merge(decode(path.split("/")[3]),str(body,"targetId"),actor,str(body,"note"))));
        }
        if (path.matches("/api/incidents/[^/]+/links/[^/]+/(acknowledge|unlink)")) {
            String[] segments = path.split("/"); String id = decode(segments[3]), caseId = decode(segments[5]);
            if (path.endsWith("/acknowledge")) engine.acknowledgeReview(id,caseId,integer(body,"expectedRevision"),actor,str(body,"note"));
            else engine.unlink(id,caseId,actor,str(body,"note"));
            return engine.read(() -> Views.detail(engine,engine.incident(id)));
        }
        if ((m = LINK.matcher(path)).matches()) {
            String id = decode(m.group(1));
            String caseId = decode(m.group(2));
            CaseLink.Status d = m.group(3).equals("confirm") ? CaseLink.Status.CONFIRMED : CaseLink.Status.REJECTED;
            Integer expectedRevision=principal!=null || body.containsKey("expectedRevision") ? integer(body,"expectedRevision") : null;
            return engine.read(() -> Views.link(engine.decide(id, caseId, d, actor, str(body, "note"),expectedRevision)));
        }
        if ((m = RESOLVE.matcher(path)).matches()) {
            String id = decode(m.group(1));
            return engine.read(() -> Views.detail(engine, engine.resolve(id, actor)));
        }
        if ((m = FOLLOWUP_DONE.matcher(path)).matches()) {
            String id = decode(m.group(1));
            return engine.read(() -> Views.followUp(engine.completeFollowUp(id, actor)));
        }
        throw EngineException.notFound("route " + path);
    }

    @SuppressWarnings("unchecked")
    private Object ingest(CaseSignalEngine engine, Map<String, Object> body) {
        Object raw = body.get("cases");
        if (!(raw instanceof List<?> list)) throw EngineException.badRequest("body must be {\"cases\": [...]}");
        if (list.size() > MAX_BATCH) throw EngineException.badRequest("at most " + MAX_BATCH + " cases per request");
        List<SupportCase> cases = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof Map)) throw EngineException.badRequest("cases[" + i + "] must be an object");
            try {
                cases.add(SupportCase.fromJson((Map<String, Object>) list.get(i)));
            } catch (IllegalArgumentException | NullPointerException e) {
                throw EngineException.badRequest("cases[" + i + "]: " + e.getMessage());
            }
        }
        return engine.read(() -> {
            long incoming = cases.stream().map(SupportCase::caseId).distinct().filter(id -> engine.findCase(id).isEmpty()).count();
            if (engine.cases().size() + incoming > 10_000) throw new EngineException(413,"workspace_capacity","A workspace supports at most 10,000 Cases; archive data before adding more");
            return engine.ingest(cases).toJson();
        });
    }

    private Object administration(HttpExchange ex, String path, AuthService.Identity identity) throws IOException {
        if (identity == null || identity.principal().service() || !identity.principal().role().canAdminister()) throw AuthException.forbidden();
        Principal principal = identity.principal(); String method = ex.getRequestMethod();
        if (method.equals("GET")) return switch (path) {
            case "/api/admin/users" -> Map.of("users",auth.store().users(principal));
            case "/api/admin/keys" -> Map.of("keys",auth.store().keys(principal));
            case "/api/admin/audit" -> Map.of("events",auth.store().securityAudit(principal,intParam(ex,"limit",100,1,500)));
            default -> throw EngineException.notFound("route " + path);
        };
        if (path.equals("/api/admin/users") && method.equals("POST")) {
            Map<String,Object> data = body(ex);
            return auth.store().createUser(principal,str(data,"username"),str(data,"password"),role(data)).toJson();
        }
        if (path.matches("/api/admin/users/[^/]+") && method.equals("PATCH")) {
            Map<String,Object> data = body(ex);
            if (!(data.get("active") instanceof Boolean active)) throw EngineException.badRequest("active must be a boolean");
            auth.store().updateUser(principal,decode(path.substring("/api/admin/users/".length())),role(data),active);
            return Map.of("status","updated");
        }
        if (path.equals("/api/admin/keys") && method.equals("POST")) {
            Map<String,Object> data = body(ex);
            return auth.store().issueKey(principal,str(data,"label"),role(data),integer(data,"days"));
        }
        if (path.matches("/api/admin/keys/[^/]+") && method.equals("DELETE")) {
            auth.store().revokeKey(principal,decode(path.substring("/api/admin/keys/".length()))); return Map.of("status","revoked");
        }
        throw new EngineException(405,"method_not_allowed","Unsupported administration action");
    }
    private static Role role(Map<String,Object> data) {
        String value=str(data,"role");
        if(value==null)throw EngineException.badRequest("role is required");
        return Role.valueOf(value);
    }
    private static int integer(Map<String,Object> body, String field) {
        Object value = body.get(field);
        if (!(value instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue()) || n.longValue() < Integer.MIN_VALUE || n.longValue() > Integer.MAX_VALUE) throw EngineException.badRequest(field + " must be an integer");
        return n.intValue();
    }
    private static String actor(HttpExchange ex, Principal principal, Map<String,Object> body) {
        if (principal == null) return str(body,"agent");
        String actor = principal.actor();
        String delegated = ex.getRequestHeaders().getFirst("X-CaseSignal-Actor");
        if (principal.service() && delegated != null) {
            if (!delegated.matches("(?:[A-Za-z0-9]{15}|[A-Za-z0-9]{18})")) throw EngineException.badRequest("Invalid delegated Salesforce actor");
            actor += "/" + delegated;
        }
        return actor;
    }
    private static Map<String,Object> caseJson(CaseSignalEngine engine, SupportCase support) {
        Map<String,Object> result = new LinkedHashMap<>(support.toJson()); result.put("revision",engine.revision(support.caseId())); return result;
    }
    private static Map<String,Object> page(HttpExchange ex, String name, List<Object> rows) {
        int offset = intParam(ex,"offset",0,0,100_000), limit = intParam(ex,"limit",100,1,500);
        int start = Math.min(offset,rows.size()), end = Math.min(start + limit,rows.size());
        return Map.of(name,rows.subList(start,end),"total",rows.size(),"offset",offset,"limit",limit,"hasMore",end < rows.size());
    }
    private static Object audit(CaseSignalEngine engine, String incidentId, String caseId, int limit) {
        return Map.of("events",engine.audit(incidentId,caseId,limit).stream().map(entry -> {
            Map<String,Object> event = new LinkedHashMap<>(); event.put("seq",entry.seq()); event.put("type",entry.type());
            event.put("at",entry.at().toString()); event.put("actor",entry.actor()); event.put("incidentId",entry.incidentId());
            event.put("caseId",entry.caseId()); event.put("summary",entry.summary()); return event;
        }).toList());
    }

    private synchronized Object evaluation() {
        if(evaluationCache!=null)return evaluationCache;
        List<Object> rows = new ArrayList<>();
        for (String name : Detector.NAMES) {
            rows.add(Evaluator.evaluate(Detector.byName(name, DetectorConfig.DEFAULT), dataset.cases(),
                    dataset.labels(), Dataset.OUTAGE_LABEL).toJson());
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("dataset", "bundled labelled dataset (" + dataset.cases().size() + " cases)");
        r.put("positiveLabel", Dataset.OUTAGE_LABEL);
        r.put("detectors", rows);
        try(InputStream input=HttpApi.class.getClassLoader().getResourceAsStream("evaluation/holdout.json")) {
            if(input!=null)r.put("holdout",dev.casesignal.eval.HoldoutReport.fromJson(Json.parseObject(new String(input.readAllBytes(),StandardCharsets.UTF_8))).toJson());
        } catch(IOException error) {throw new IllegalStateException("Bundled evaluation report cannot be read",error);}
        evaluationCache=r;return r;
    }

    private static Map<String, Object> body(HttpExchange ex) throws IOException {
        String ct = ex.getRequestHeaders().getFirst("Content-Type");
        if (ct == null || !ct.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            throw new EngineException(415, "unsupported_media_type", "POST bodies must be application/json");
        }
        byte[] bytes;
        try (InputStream in = ex.getRequestBody()) {
            bytes = in.readNBytes(MAX_BODY + 1);
        }
        if (bytes.length > MAX_BODY) throw new EngineException(413, "too_large", "body exceeds " + MAX_BODY + " bytes");
        String text = new String(bytes, StandardCharsets.UTF_8).strip();
        if (text.isEmpty()) return Map.of();
        return Json.parseObject(text);
    }

    private static String str(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null) return null;
        if (!(v instanceof String s)) throw EngineException.badRequest(key + " must be a string");
        return s;
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new LinkedHashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return m;
        for (String part : q.split("&")) {
            int eq = part.indexOf('=');
            if (eq < 0) m.put(decode(part), "");
            else m.put(decode(part.substring(0, eq)), decode(part.substring(eq + 1)));
        }
        return m;
    }

    private static int intParam(HttpExchange ex, String name, int def, int min, int max) {
        String v = query(ex).get(name);
        if (v == null || v.isEmpty()) return def;
        int n;
        try {
            n = Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw EngineException.badRequest(name + " must be an integer");
        }
        if (n < min || n > max) throw EngineException.badRequest(name + " must be between " + min + " and " + max);
        return n;
    }

    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", code);
        m.put("message", message);
        return m;
    }

    private int serveStatic(HttpExchange ex, String path) throws IOException {
        String res = STATIC.get(path);
        if (res == null || !ex.getRequestMethod().equals("GET")) {
            send(ex, 404, error("not_found", "not found"));
            return 404;
        }
        byte[] bytes;
        try (InputStream in = HttpApi.class.getClassLoader().getResourceAsStream(res)) {
            if (in == null) {
                send(ex, 404, error("not_found", "console asset missing: " + res));
                return 404;
            }
            bytes = in.readAllBytes();
        }
        String type = res.endsWith(".html") ? "text/html" : res.endsWith(".js") ? "text/javascript" : "text/css";
        ex.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        ex.getResponseHeaders().set("Content-Security-Policy",
                "default-src 'self'; style-src 'self'; script-src 'self'; frame-ancestors 'none'");
        securityHeaders(ex);
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
        return 200;
    }

    private static void securityHeaders(HttpExchange ex) {
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        ex.getResponseHeaders().set("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
        ex.getResponseHeaders().set("X-Frame-Options", "DENY");
    }

    private static void sendText(HttpExchange ex, int status, String body, String contentType) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8); securityHeaders(ex);
        ex.getResponseHeaders().set("Content-Type",contentType); ex.sendResponseHeaders(status,bytes.length);
        try (OutputStream stream = ex.getResponseBody()) { stream.write(bytes); }
    }

    private static void send(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        securityHeaders(ex);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
