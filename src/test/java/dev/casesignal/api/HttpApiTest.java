package dev.casesignal.api;

import dev.casesignal.data.DatasetGenerator;
import dev.casesignal.detect.DetectorConfig;
import dev.casesignal.detect.HybridDetector;
import dev.casesignal.engine.CaseSignalEngine;
import dev.casesignal.json.Json;
import dev.casesignal.store.EventLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.casesignal.TestCases.CLOCK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end demo flow over real HTTP: replay, review, resolve, follow up, replay again. */
class HttpApiTest {
    @TempDir
    Path dir;
    private EventLog log;
    private HttpApi api;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void start() throws Exception {
        log = new EventLog(dir.resolve("events.jsonl"));
        CaseSignalEngine engine = new CaseSignalEngine(log, new HybridDetector(DetectorConfig.DEFAULT), CLOCK);
        api = new HttpApi(engine, DatasetGenerator.generate(), "127.0.0.1", 0);
        api.start();
    }

    @AfterEach
    void stop() throws Exception {
        api.stop();
        log.close();
    }

    private HttpResponse<String> send(String method, String path, String body, String contentType, String host)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + api.port() + path));
        if (contentType != null) b.header("Content-Type", contentType);
        if (host != null) b.header("Host", host);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> get(String path) throws Exception {
        HttpResponse<String> r = send("GET", path, null, null, null);
        assertEquals(200, r.statusCode(), r.body());
        return Json.parseObject(r.body());
    }

    private Map<String, Object> post(String path, String body) throws Exception {
        HttpResponse<String> r = send("POST", path, body, "application/json", null);
        assertEquals(200, r.statusCode(), r.body());
        return Json.parseObject(r.body());
    }

    @Test
    @SuppressWarnings("unchecked")
    void fullDemoFlowIsIdempotent() throws Exception {
        Map<String, Object> first = post("/api/replay", "{}");
        assertEquals(100L, first.get("ingested"));
        assertEquals(1L, first.get("newIncidents"));

        List<Object> incidents = (List<Object>) get("/api/incidents").get("incidents");
        assertEquals(1, incidents.size());
        String id = (String) ((Map<String, Object>) incidents.get(0)).get("incidentId");
        Map<String, Object> detail = get("/api/incidents/" + id);
        List<Object> links = (List<Object>) detail.get("links");
        assertTrue(links.size() >= 24);
        for (Object o : links) {
            Map<String, Object> l = (Map<String, Object>) o;
            assertTrue(!((List<Object>) l.get("reasons")).isEmpty(), "every suggestion explains itself");
            post("/api/incidents/" + id + "/links/" + l.get("caseId") + "/confirm", "{\"agent\":\"ana\"}");
        }
        Map<String, Object> resolved = post("/api/incidents/" + id + "/resolve", "{\"agent\":\"lead\"}");
        assertEquals("RESOLVED", resolved.get("status"));
        int fus = ((List<Object>) get("/api/followups?status=OPEN").get("followUps")).size();
        assertTrue(fus > 0 && fus < links.size(), "one follow-up per customer, fewer than cases");

        Map<String, Object> again = post("/api/replay", "{}");
        assertEquals(0L, again.get("ingested"));
        assertEquals(100L, again.get("duplicates"));
        assertEquals(0L, again.get("newIncidents"));
        assertEquals(0L, again.get("newSuggestions"));
        assertEquals(0L, again.get("newFollowUps"));
        assertEquals(fus, ((List<Object>) get("/api/followups").get("followUps")).size());

        Map<String, Object> tl = get("/api/timeline?bucketMinutes=5");
        long total = 0;
        for (Object b : (List<Object>) tl.get("buckets")) total += (Long) ((Map<String, Object>) b).get("total");
        assertEquals(100, total);
        assertEquals(3, ((List<Object>) get("/api/evaluation").get("detectors")).size());
    }

    @Test
    void contradictingDecisionIs409AndUnknownIs404() throws Exception {
        post("/api/replay", "{}");
        @SuppressWarnings("unchecked")
        Map<String, Object> inc = (Map<String, Object>) ((List<Object>) get("/api/incidents").get("incidents")).get(0);
        String id = (String) inc.get("incidentId");
        @SuppressWarnings("unchecked")
        String caseId = (String) ((Map<String, Object>) ((List<Object>) get("/api/incidents/" + id).get("links")).get(0))
                .get("caseId");
        post("/api/incidents/" + id + "/links/" + caseId + "/reject", "{\"agent\":\"ana\"}");
        assertEquals(409, send("POST", "/api/incidents/" + id + "/links/" + caseId + "/confirm", "{\"agent\":\"b\"}",
                "application/json", null).statusCode());
        assertEquals(404, send("GET", "/api/incidents/INC-NOPE", null, null, null).statusCode());
        assertEquals(404, send("GET", "/api/nothing", null, null, null).statusCode());
    }

    @Test
    void rejectsCrossSiteAndMalformedRequests() throws Exception {
        assertEquals(415, send("POST", "/api/replay", "{}", "text/plain", null).statusCode());
        assertEquals(400, send("POST", "/api/cases", "{\"cases\":[{\"caseId\":\"x\"}]}", "application/json", null)
                .statusCode());
        assertEquals(400, send("POST", "/api/cases", "{not json", "application/json", null).statusCode());
        assertEquals(400, send("GET", "/api/timeline?bucketMinutes=0", null, null, null).statusCode());
        assertEquals(405, send("DELETE", "/api/cases", null, null, null).statusCode());
        assertEquals(400, send("POST", "/api/incidents/x/resolve", "[]", "application/json", null).statusCode());
    }

    @Test
    void foreignHostHeaderIsRefused() throws Exception {
        assertTrue(rawStatusLine("evil.example").contains(" 403 "));
        assertTrue(rawStatusLine("localhost:" + api.port()).contains(" 200 "));
    }

    private String rawStatusLine(String host) throws Exception {
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", api.port())) {
            s.getOutputStream().write(("GET /api/health HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    java.nio.charset.StandardCharsets.US_ASCII)).readLine();
        }
    }

    @Test
    void servesConsoleWithSecurityHeaders() throws Exception {
        HttpResponse<String> r = send("GET", "/", null, null, null);
        assertEquals(200, r.statusCode());
        assertTrue(r.body().contains("CaseSignal"));
        assertTrue(r.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'self'"));
        assertEquals("nosniff", r.headers().firstValue("X-Content-Type-Options").orElse(""));
        assertEquals(200, send("GET", "/app.js", null, null, null).statusCode());
        assertEquals(404, send("GET", "/../pom.xml", null, null, null).statusCode());
    }
}
