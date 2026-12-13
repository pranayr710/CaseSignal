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
    private final Dataset dataset;
    private final String host;
    private final HttpServer server;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    public HttpApi(CaseSignalEngine engine, Dataset dataset, String host, int port) throws IOException {
        this.engine = engine;
        this.dataset = dataset;
        this.host = host;
        server = HttpServer.create(new InetSocketAddress(host, port), 0);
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
        try (ex) {
            String path = ex.getRequestURI().getRawPath();
            try {
                if (!hostAllowed(ex)) {
                    send(ex, 403, error("forbidden_host", "unexpected Host header"));
                    return;
                }
                if (path.startsWith("/api/")) {
                    send(ex, 200, route(ex, path));
                } else {
                    serveStatic(ex, path);
                }
            } catch (EngineException e) {
                send(ex, e.status, error(e.code, e.getMessage()));
            } catch (JsonException | IllegalArgumentException e) {
                send(ex, 400, error("bad_request", e.getMessage()));
            } catch (RuntimeException e) {
                LOG.log(Level.SEVERE, "request failed: " + path, e);
                send(ex, 500, error("internal", "internal error"));
            }
        }
    }

    private boolean hostAllowed(HttpExchange ex) {
        String bound = host.toLowerCase(Locale.ROOT);
        boolean loopback = bound.equals("127.0.0.1") || bound.equals("localhost") || bound.equals("::1");
        if (!loopback) return true;
        String h = ex.getRequestHeaders().getFirst("Host");
        if (h == null) return false;
        h = h.toLowerCase(Locale.ROOT).replaceFirst(":\\d+$", "");
        return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("[::1]");
    }

    private Object route(HttpExchange ex, String path) throws IOException {
        String method = ex.getRequestMethod();
        Matcher m;
        if (method.equals("GET")) {
            switch (path) {
                case "/api/health" -> {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("status", "ok");
                    r.put("events", engine.eventCount());
                    r.put("detector", engine.detectorName());
                    return r;
                }
                case "/api/cases" -> {
                    return Map.of("cases", engine.cases().stream().map(SupportCase::toJson).toList());
                }
                case "/api/timeline" -> {
                    int bucket = intParam(ex, "bucketMinutes", 5, 1, 240);
                    return engine.read(() -> Views.timeline(engine, bucket));
                }
                case "/api/incidents" -> {
                    return engine.read(() -> Map.of("incidents", engine.incidents().stream().map(Views::summary).toList()));
                }
                case "/api/followups" -> {
                    String s = query(ex).get("status");
                    FollowUp.Status st = s == null || s.isEmpty() ? null : FollowUp.Status.valueOf(s.toUpperCase(Locale.ROOT));
                    return engine.read(() -> Map.of("followUps", engine.followUps(st).stream().map(Views::followUp).toList()));
                }
                case "/api/evaluation" -> {
                    return evaluation();
                }
                default -> {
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
        if (path.equals("/api/cases")) return ingest(body);
        if (path.equals("/api/replay")) return engine.ingest(dataset.cases()).toJson();
        if ((m = LINK.matcher(path)).matches()) {
            String id = decode(m.group(1));
            String caseId = decode(m.group(2));
            CaseLink.Status d = m.group(3).equals("confirm") ? CaseLink.Status.CONFIRMED : CaseLink.Status.REJECTED;
            return engine.read(() -> Views.link(engine.decide(id, caseId, d, str(body, "agent"), str(body, "note"))));
        }
        if ((m = RESOLVE.matcher(path)).matches()) {
            String id = decode(m.group(1));
            return engine.read(() -> Views.detail(engine, engine.resolve(id, str(body, "agent"))));
        }
        if ((m = FOLLOWUP_DONE.matcher(path)).matches()) {
            String id = decode(m.group(1));
            return engine.read(() -> Views.followUp(engine.completeFollowUp(id, str(body, "agent"))));
        }
        throw EngineException.notFound("route " + path);
    }

    @SuppressWarnings("unchecked")
    private Object ingest(Map<String, Object> body) {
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
        return engine.ingest(cases).toJson();
    }

    private Object evaluation() {
        List<Object> rows = new ArrayList<>();
        for (String name : Detector.NAMES) {
            rows.add(Evaluator.evaluate(Detector.byName(name, DetectorConfig.DEFAULT), dataset.cases(),
                    dataset.labels(), Dataset.OUTAGE_LABEL).toJson());
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("dataset", "bundled labelled dataset (" + dataset.cases().size() + " cases)");
        r.put("positiveLabel", Dataset.OUTAGE_LABEL);
        r.put("detectors", rows);
        return r;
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

    private void serveStatic(HttpExchange ex, String path) throws IOException {
        String res = STATIC.get(path);
        if (res == null || !ex.getRequestMethod().equals("GET")) {
            send(ex, 404, error("not_found", "not found"));
            return;
        }
        byte[] bytes;
        try (InputStream in = HttpApi.class.getClassLoader().getResourceAsStream(res)) {
            if (in == null) {
                send(ex, 404, error("not_found", "console asset missing: " + res));
                return;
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
    }

    private static void securityHeaders(HttpExchange ex) {
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("Referrer-Policy", "no-referrer");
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
