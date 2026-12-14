package dev.casesignal.data;

import dev.casesignal.json.Json;
import dev.casesignal.model.SupportCase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Holdout evaluation data: cases in <em>arrival</em> order, ground-truth labels and arrival times,
 * stored in three separate files so detectors can never read labels.
 *
 * <ul>
 *   <li>{@code cases.jsonl} — one case per line, in arrival order (createdAt can be earlier for late arrivals)</li>
 *   <li>{@code labels.csv} — {@code caseId,label}; label is {@code incident:<name>} or {@code unrelated:<kind>}</li>
 *   <li>{@code arrivals.csv} — {@code caseId,arrivedAt} (ISO-8601 UTC)</li>
 * </ul>
 */
public record HoldoutDataset(String name, long seed, List<SupportCase> cases, Map<String, String> labels,
                             Map<String, Instant> arrivals) {
    public static final String INCIDENT_PREFIX = "incident:";
    public static final String UNRELATED_PREFIX = "unrelated:";

    public HoldoutDataset {
        cases = List.copyOf(cases);
        labels = Collections.unmodifiableMap(new LinkedHashMap<>(labels));
        arrivals = Collections.unmodifiableMap(new LinkedHashMap<>(arrivals));
        for (SupportCase c : cases) {
            if (!labels.containsKey(c.caseId())) throw new IllegalArgumentException("no label for " + c.caseId());
            if (!arrivals.containsKey(c.caseId())) throw new IllegalArgumentException("no arrival for " + c.caseId());
        }
        if (labels.size() != cases.size() || arrivals.size() != cases.size()) {
            throw new IllegalArgumentException("labels/arrivals must cover exactly the cases");
        }
        for (String l : labels.values()) {
            if (!l.startsWith(INCIDENT_PREFIX) && !l.startsWith(UNRELATED_PREFIX)) {
                throw new IllegalArgumentException("label must start with incident: or unrelated: — " + l);
            }
        }
    }

    public static boolean isIncident(String label) {
        return label != null && label.startsWith(INCIDENT_PREFIX);
    }

    public void write(Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("cases.jsonl"), casesJsonl(), StandardCharsets.UTF_8);
        StringBuilder l = new StringBuilder("caseId,label\n");
        StringBuilder a = new StringBuilder("caseId,arrivedAt\n");
        for (SupportCase c : cases) {
            l.append(c.caseId()).append(',').append(labels.get(c.caseId())).append('\n');
            a.append(c.caseId()).append(',').append(arrivals.get(c.caseId())).append('\n');
        }
        Files.writeString(dir.resolve("labels.csv"), l, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("arrivals.csv"), a, StandardCharsets.UTF_8);
    }

    public String casesJsonl() {
        StringBuilder sb = new StringBuilder();
        for (SupportCase c : cases) sb.append(Json.write(c.toJson())).append('\n');
        return sb.toString();
    }

    /** SHA-256 of the canonical cases file, so a report names exactly the data it measured. */
    public String casesSha256() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(casesJsonl().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static HoldoutDataset read(Path dir, String name, long seed) throws IOException {
        List<SupportCase> cases = new ArrayList<>(Dataset.readCases(dir.resolve("cases.jsonl")));
        Map<String, String> labels = Dataset.readLabels(dir.resolve("labels.csv"));
        Map<String, Instant> arrivals = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : Dataset.readLabels(dir.resolve("arrivals.csv")).entrySet()) {
            arrivals.put(e.getKey(), Instant.parse(e.getValue()));
        }
        return new HoldoutDataset(name, seed, cases, labels, arrivals);
    }
}
