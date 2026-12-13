package dev.casesignal.model;

import dev.casesignal.json.JsonWritable;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One inbound support case. Deliberately carries no label: labels live in a separate file and
 * only the evaluator reads them, so detectors cannot leak ground truth.
 */
public record SupportCase(
        String caseId,
        String customerId,
        String product,
        String errorCode,
        String provider,
        String subject,
        String description,
        Instant createdAt,
        String channel) implements JsonWritable {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final int MAX_SHORT = 200;
    private static final int MAX_TEXT = 10_000;

    public SupportCase {
        caseId = id("caseId", caseId);
        customerId = id("customerId", customerId);
        product = required("product", product, MAX_SHORT);
        errorCode = optional("errorCode", errorCode, MAX_SHORT);
        provider = optional("provider", provider, MAX_SHORT);
        subject = required("subject", subject, MAX_SHORT);
        description = description == null ? "" : limit("description", description, MAX_TEXT);
        Objects.requireNonNull(createdAt, "createdAt is required");
        channel = optional("channel", channel, MAX_SHORT);
        if (channel == null) channel = "web";
    }

    /** Text used by similarity detectors. */
    public String text() {
        return subject + " " + description;
    }

    public static SupportCase fromJson(Map<String, Object> m) {
        Object created = m.get("createdAt");
        if (!(created instanceof String s)) throw new IllegalArgumentException("createdAt must be an ISO-8601 string");
        Instant at;
        try {
            at = Instant.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("createdAt is not ISO-8601 UTC: " + s);
        }
        return new SupportCase(str(m, "caseId"), str(m, "customerId"), str(m, "product"), str(m, "errorCode"),
                str(m, "provider"), str(m, "subject"), str(m, "description"), at, str(m, "channel"));
    }

    @Override
    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("caseId", caseId);
        m.put("customerId", customerId);
        m.put("product", product);
        m.put("errorCode", errorCode);
        m.put("provider", provider);
        m.put("subject", subject);
        m.put("description", description);
        m.put("createdAt", createdAt.toString());
        m.put("channel", channel);
        return m;
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null) return null;
        if (!(v instanceof String s)) throw new IllegalArgumentException(k + " must be a string");
        return s;
    }

    private static String id(String field, String v) {
        if (v == null || !ID.matcher(v).matches()) {
            throw new IllegalArgumentException(field + " must match " + ID.pattern());
        }
        return v;
    }

    private static String required(String field, String v, int max) {
        if (v == null || v.isBlank()) throw new IllegalArgumentException(field + " is required");
        return limit(field, v.strip(), max);
    }

    private static String optional(String field, String v, int max) {
        if (v == null || v.isBlank()) return null;
        return limit(field, v.strip(), max);
    }

    private static String limit(String field, String v, int max) {
        if (v.length() > max) throw new IllegalArgumentException(field + " exceeds " + max + " characters");
        return v;
    }
}
