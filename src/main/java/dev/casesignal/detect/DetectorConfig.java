package dev.casesignal.detect;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Detection thresholds. Defaults were fixed before looking at the evaluation results and are
 * not tuned on the bundled dataset; robustness across seeds is evaluated separately.
 *
 * @param burstWindow   how far back matching unclustered cases count toward a burst
 * @param minBurst      matching cases (including the newest) needed inside burstWindow to open an incident
 * @param gap           a case joins an open incident only within this time of the incident's last case
 * @param maxSpan       ...and only within this time of the incident's first case (stops sliding chains)
 * @param textThreshold cosine similarity needed for a text-based match
 * @param errorFamilies explicit error code → family name. Codes in one family group together (same
 *                      product and provider still required); unmapped codes only match themselves.
 */
public record DetectorConfig(Duration burstWindow, int minBurst, Duration gap, Duration maxSpan,
                             double textThreshold, Map<String, String> errorFamilies) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.:-]{0,63}");

    /** Payment-gateway availability errors (service unavailable / gateway timeout). */
    public static final String GATEWAY_AVAILABILITY = "gateway-availability";

    public static final Map<String, String> DEFAULT_FAMILIES = Map.of(
            "PAY-503", GATEWAY_AVAILABILITY,
            "PAY-504", GATEWAY_AVAILABILITY);

    public static final DetectorConfig DEFAULT = new DetectorConfig(
            Duration.ofMinutes(30), 5, Duration.ofMinutes(30), Duration.ofHours(4), 0.35, DEFAULT_FAMILIES);

    /** Without error families: every error code only matches itself. */
    public DetectorConfig(Duration burstWindow, int minBurst, Duration gap, Duration maxSpan, double textThreshold) {
        this(burstWindow, minBurst, gap, maxSpan, textThreshold, Map.of());
    }

    public DetectorConfig {
        if (minBurst < 2) throw new IllegalArgumentException("minBurst must be >= 2");
        if (!(textThreshold > 0 && textThreshold <= 1)) throw new IllegalArgumentException("textThreshold must be in (0,1]");
        Objects.requireNonNull(burstWindow, "burstWindow");
        Objects.requireNonNull(gap, "gap");
        Objects.requireNonNull(maxSpan, "maxSpan");
        if (burstWindow.isNegative() || gap.isNegative() || maxSpan.isNegative()) {
            throw new IllegalArgumentException("durations must be non-negative");
        }
        Map<String, String> fam = new TreeMap<>();
        if (errorFamilies != null) {
            for (Map.Entry<String, String> e : errorFamilies.entrySet()) {
                if (e.getKey() == null || !NAME.matcher(e.getKey()).matches()
                        || e.getValue() == null || !NAME.matcher(e.getValue()).matches()) {
                    throw new IllegalArgumentException("error family entries must match " + NAME.pattern()
                            + ": " + e.getKey() + " -> " + e.getValue());
                }
                fam.put(e.getKey(), e.getValue());
            }
        }
        errorFamilies = Collections.unmodifiableMap(fam);
    }

    public DetectorConfig withErrorFamilies(Map<String, String> families) {
        return new DetectorConfig(burstWindow, minBurst, gap, maxSpan, textThreshold, families);
    }

    /** Family of an error code, or null when it has none (or the code is null). */
    public String familyOf(String errorCode) {
        return errorCode == null ? null : errorFamilies.get(errorCode);
    }

    /** All codes in a family, sorted. */
    public List<String> codesIn(String family) {
        return errorFamilies.entrySet().stream().filter(e -> e.getValue().equals(family)).map(Map.Entry::getKey)
                .toList();
    }
}
