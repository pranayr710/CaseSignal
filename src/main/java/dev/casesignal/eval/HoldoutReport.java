package dev.casesignal.eval;

import dev.casesignal.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Loadable holdout benchmark report (schema {@value #SCHEMA}). {@link #toJson()} gives a plain
 * map/list tree suitable for embedding in an API response; {@link #fromJson(Map)} and
 * {@link #load(Path)} read it back and reject unknown schema versions. Ratios with a zero
 * denominator are JSON {@code null}; latency of an undetected incident is {@code null}.
 */
public record HoldoutReport(String schema, Dataset dataset, Map<String, Object> config,
                            List<DetectorResult> detectors, List<String> methodology, List<String> limitations) {
    public static final String SCHEMA = "casesignal.holdout-report/v1";

    public HoldoutReport {
        if (!SCHEMA.equals(schema)) throw new IllegalArgumentException("unsupported report schema: " + schema);
        config = Map.copyOf(new TreeMap<>(config));
        detectors = List.copyOf(detectors);
        methodology = List.copyOf(methodology);
        limitations = List.copyOf(limitations);
    }

    public record Dataset(String name, long seed, int cases, int incidents, int incidentCases, int unrelatedCases,
                          int lateArrivals, int emptyDescriptions, int noErrorCode, String casesSha256) {}

    public record IncidentResult(String label, int cases, boolean detected, String onset, String detectedAt,
                                 Double latencyFromOnsetMinutes, Double latencyFromFirstArrivalMinutes,
                                 Integer casesArrivedAtDetection, int proposals, int duplicates, int linkedCases,
                                 int suggested, Double recall, Double precision) {}

    public record DetectorResult(String detector, int incidents, int incidentsDetected, List<String> missedIncidents,
                                 int proposals, int falseIncidents, int duplicateIncidents, int incidentCases,
                                 int linkedIncidentCases, int suggestions, int correctSuggestions, int falseLinks,
                                 Double recall, Double precision, Double falseLinkRate, int unrelatedCases,
                                 int unrelatedCasesLinked, Double unrelatedLinkRate,
                                 Map<String, Integer> unrelatedLinkedByKind, long predictedPairs, long truePairs,
                                 long correctPairs, Double pairwisePrecision, Double pairwiseRecall,
                                 List<IncidentResult> perIncident) {
        public DetectorResult {
            missedIncidents = List.copyOf(missedIncidents);
            unrelatedLinkedByKind = java.util.Collections.unmodifiableMap(new TreeMap<>(unrelatedLinkedByKind));
            perIncident = List.copyOf(perIncident);
        }
    }

    // ------------------------------------------------------------------ JSON

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema", schema);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", dataset.name());
        d.put("seed", dataset.seed());
        d.put("cases", dataset.cases());
        d.put("incidents", dataset.incidents());
        d.put("incidentCases", dataset.incidentCases());
        d.put("unrelatedCases", dataset.unrelatedCases());
        d.put("lateArrivals", dataset.lateArrivals());
        d.put("emptyDescriptions", dataset.emptyDescriptions());
        d.put("noErrorCode", dataset.noErrorCode());
        d.put("casesSha256", dataset.casesSha256());
        m.put("dataset", d);
        m.put("config", new TreeMap<>(config));
        List<Object> ds = new ArrayList<>();
        for (DetectorResult r : detectors) ds.add(detectorJson(r));
        m.put("detectors", ds);
        m.put("methodology", methodology);
        m.put("limitations", limitations);
        return m;
    }

    private static Map<String, Object> detectorJson(DetectorResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("detector", r.detector());
        m.put("incidents", r.incidents());
        m.put("incidentsDetected", r.incidentsDetected());
        m.put("missedIncidents", r.missedIncidents());
        m.put("proposals", r.proposals());
        m.put("falseIncidents", r.falseIncidents());
        m.put("duplicateIncidents", r.duplicateIncidents());
        m.put("incidentCases", r.incidentCases());
        m.put("linkedIncidentCases", r.linkedIncidentCases());
        m.put("suggestions", r.suggestions());
        m.put("correctSuggestions", r.correctSuggestions());
        m.put("falseLinks", r.falseLinks());
        m.put("recall", r.recall());
        m.put("precision", r.precision());
        m.put("falseLinkRate", r.falseLinkRate());
        m.put("unrelatedCases", r.unrelatedCases());
        m.put("unrelatedCasesLinked", r.unrelatedCasesLinked());
        m.put("unrelatedLinkRate", r.unrelatedLinkRate());
        m.put("unrelatedLinkedByKind", new TreeMap<>(r.unrelatedLinkedByKind()));
        m.put("predictedPairs", r.predictedPairs());
        m.put("truePairs", r.truePairs());
        m.put("correctPairs", r.correctPairs());
        m.put("pairwisePrecision", r.pairwisePrecision());
        m.put("pairwiseRecall", r.pairwiseRecall());
        List<Object> per = new ArrayList<>();
        for (IncidentResult i : r.perIncident()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("label", i.label());
            x.put("cases", i.cases());
            x.put("detected", i.detected());
            x.put("onset", i.onset());
            x.put("detectedAt", i.detectedAt());
            x.put("latencyFromOnsetMinutes", i.latencyFromOnsetMinutes());
            x.put("latencyFromFirstArrivalMinutes", i.latencyFromFirstArrivalMinutes());
            x.put("casesArrivedAtDetection", i.casesArrivedAtDetection());
            x.put("proposals", i.proposals());
            x.put("duplicates", i.duplicates());
            x.put("linkedCases", i.linkedCases());
            x.put("suggested", i.suggested());
            x.put("recall", i.recall());
            x.put("precision", i.precision());
            per.add(x);
        }
        m.put("perIncident", per);
        return m;
    }

    public String toJsonString() {
        return Json.write(toJson());
    }

    public void write(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(file, toJsonString() + "\n", StandardCharsets.UTF_8);
    }

    public static HoldoutReport load(Path file) throws IOException {
        return fromJson(Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)));
    }

    public static HoldoutReport fromJson(Map<String, Object> m) {
        Map<String, Object> d = obj(m, "dataset");
        Dataset ds = new Dataset(str(d, "name"), lng(d, "seed"), integer(d, "cases"), integer(d, "incidents"),
                integer(d, "incidentCases"), integer(d, "unrelatedCases"), integer(d, "lateArrivals"),
                integer(d, "emptyDescriptions"), integer(d, "noErrorCode"), str(d, "casesSha256"));
        List<DetectorResult> rs = new ArrayList<>();
        for (Object o : list(m, "detectors")) rs.add(detectorFromJson(asObj(o, "detectors[]")));
        return new HoldoutReport(str(m, "schema"), ds, obj(m, "config"), rs, strings(m, "methodology"),
                strings(m, "limitations"));
    }

    private static DetectorResult detectorFromJson(Map<String, Object> m) {
        List<IncidentResult> per = new ArrayList<>();
        for (Object o : list(m, "perIncident")) {
            Map<String, Object> x = asObj(o, "perIncident[]");
            per.add(new IncidentResult(str(x, "label"), integer(x, "cases"), bool(x, "detected"), str(x, "onset"),
                    optStr(x, "detectedAt"), dbl(x, "latencyFromOnsetMinutes"),
                    dbl(x, "latencyFromFirstArrivalMinutes"), optInt(x, "casesArrivedAtDetection"),
                    integer(x, "proposals"), integer(x, "duplicates"), integer(x, "linkedCases"),
                    integer(x, "suggested"), dbl(x, "recall"), dbl(x, "precision")));
        }
        Map<String, Integer> byKind = new TreeMap<>();
        for (Map.Entry<String, Object> e : obj(m, "unrelatedLinkedByKind").entrySet()) {
            byKind.put(e.getKey(), Math.toIntExact(num(e.getValue(), e.getKey()).longValue()));
        }
        return new DetectorResult(str(m, "detector"), integer(m, "incidents"), integer(m, "incidentsDetected"),
                strings(m, "missedIncidents"), integer(m, "proposals"), integer(m, "falseIncidents"),
                integer(m, "duplicateIncidents"), integer(m, "incidentCases"), integer(m, "linkedIncidentCases"),
                integer(m, "suggestions"), integer(m, "correctSuggestions"), integer(m, "falseLinks"),
                dbl(m, "recall"), dbl(m, "precision"), dbl(m, "falseLinkRate"), integer(m, "unrelatedCases"),
                integer(m, "unrelatedCasesLinked"), dbl(m, "unrelatedLinkRate"), byKind, lng(m, "predictedPairs"),
                lng(m, "truePairs"), lng(m, "correctPairs"), dbl(m, "pairwisePrecision"), dbl(m, "pairwiseRecall"),
                per);
    }

    // ------------------------------------------------------------------ strict field readers

    private static Object req(Map<String, Object> m, String k) {
        if (!m.containsKey(k)) throw new IllegalArgumentException("missing field: " + k);
        return m.get(k);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObj(Object o, String k) {
        if (!(o instanceof Map)) throw new IllegalArgumentException(k + " must be an object");
        return (Map<String, Object>) o;
    }

    private static Map<String, Object> obj(Map<String, Object> m, String k) {
        return asObj(req(m, k), k);
    }

    private static List<?> list(Map<String, Object> m, String k) {
        if (!(req(m, k) instanceof List<?> l)) throw new IllegalArgumentException(k + " must be an array");
        return l;
    }

    private static List<String> strings(Map<String, Object> m, String k) {
        List<String> out = new ArrayList<>();
        for (Object o : list(m, k)) {
            if (!(o instanceof String s)) throw new IllegalArgumentException(k + " must contain strings");
            out.add(s);
        }
        return out;
    }

    private static String str(Map<String, Object> m, String k) {
        if (!(req(m, k) instanceof String s)) throw new IllegalArgumentException(k + " must be a string");
        return s;
    }

    private static String optStr(Map<String, Object> m, String k) {
        Object o = req(m, k);
        if (o == null) return null;
        if (!(o instanceof String s)) throw new IllegalArgumentException(k + " must be a string or null");
        return s;
    }

    private static boolean bool(Map<String, Object> m, String k) {
        if (!(req(m, k) instanceof Boolean b)) throw new IllegalArgumentException(k + " must be a boolean");
        return b;
    }

    private static Number num(Object o, String k) {
        if (!(o instanceof Number n)) throw new IllegalArgumentException(k + " must be a number");
        return n;
    }

    private static long lng(Map<String, Object> m, String k) {
        Object o = req(m, k);
        if (!(o instanceof Long l)) throw new IllegalArgumentException(k + " must be an integer");
        return l;
    }

    private static int integer(Map<String, Object> m, String k) {
        return Math.toIntExact(lng(m, k));
    }

    private static Integer optInt(Map<String, Object> m, String k) {
        return req(m, k) == null ? null : integer(m, k);
    }

    private static Double dbl(Map<String, Object> m, String k) {
        Object o = req(m, k);
        return o == null ? null : num(o, k).doubleValue();
    }
}
