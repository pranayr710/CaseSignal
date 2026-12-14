package dev.casesignal.ops;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Bounded-cardinality Prometheus metrics. Never labels a metric with customer or tenant identifiers. */
public final class Metrics {
    private record Key(String method, String route, int status) { }
    private final Map<Key,LongAdder> requests = new ConcurrentHashMap<>();
    private final LongAdder count = new LongAdder(), totalMicros = new LongAdder();
    private final long[] bounds = {5_000,10_000,25_000,50_000,100_000,250_000,500_000,1_000_000,2_000_000,5_000_000};
    private final LongAdder[] buckets = java.util.stream.IntStream.range(0, bounds.length).mapToObj(i -> new LongAdder()).toArray(LongAdder[]::new);
    public void record(String method, String path, int status, long nanos) {
        String safeMethod = Set.of("GET","POST","PUT","PATCH","DELETE","OPTIONS","HEAD").contains(method) ? method : "OTHER";
        String route = route(path); requests.computeIfAbsent(new Key(safeMethod, route, status), ignored -> new LongAdder()).increment();
        long micros = Math.max(0, nanos / 1000); count.increment(); totalMicros.add(micros);
        for (int i = 0; i < bounds.length; i++) if (micros <= bounds[i]) buckets[i].increment();
    }
    public static String route(String path) {
        if (path.startsWith("/api/incidents/")) return "/api/incidents/:id";
        if (path.startsWith("/api/cases/")) return "/api/cases/:id";
        if (path.startsWith("/api/followups/")) return "/api/followups/:id";
        if (path.startsWith("/api/admin/")) return "/api/admin";
        return Set.of("/api/auth/login","/api/auth/logout","/api/auth/me","/api/auth/password","/api/cases","/api/incidents","/api/followups","/api/timeline","/api/evaluation","/api/health","/api/overview","/api/replay","/api/audit","/live","/ready","/metrics","/","/app.js","/app.css","/index.html").contains(path) ? path : "other";
    }
    public String prometheus() {
        StringBuilder result = new StringBuilder("# HELP casesignal_http_requests_total Completed HTTP requests\n# TYPE casesignal_http_requests_total counter\n");
        requests.entrySet().stream().sorted(Comparator.comparing(e -> e.getKey().toString())).forEach(e -> {
            Key key = e.getKey(); result.append("casesignal_http_requests_total{method=\"").append(key.method()).append("\",route=\"").append(key.route()).append("\",status=\"").append(key.status()).append("\"} ").append(e.getValue().sum()).append('\n');
        });
        result.append("# HELP casesignal_http_request_duration_seconds HTTP duration\n# TYPE casesignal_http_request_duration_seconds histogram\n");
        for (int i = 0; i < bounds.length; i++) result.append("casesignal_http_request_duration_seconds_bucket{le=\"").append(bounds[i] / 1_000_000.0).append("\"} ").append(buckets[i].sum()).append('\n');
        return result.append("casesignal_http_request_duration_seconds_bucket{le=\"+Inf\"} ").append(count.sum()).append('\n')
                .append("casesignal_http_request_duration_seconds_count ").append(count.sum()).append('\n')
                .append("casesignal_http_request_duration_seconds_sum ").append(totalMicros.sum() / 1_000_000.0).append('\n').toString();
    }
}
