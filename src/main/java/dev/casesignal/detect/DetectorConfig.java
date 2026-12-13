package dev.casesignal.detect;

import java.time.Duration;

/**
 * Detection thresholds. Defaults were fixed before looking at the evaluation results and are
 * not tuned on the bundled dataset; robustness across seeds is evaluated separately.
 *
 * @param burstWindow   how far back matching unclustered cases count toward a burst
 * @param minBurst      matching cases (including the newest) needed inside burstWindow to open an incident
 * @param gap           a case joins an open incident only within this time of the incident's last case
 * @param maxSpan       ...and only within this time of the incident's first case (stops sliding chains)
 * @param textThreshold cosine similarity needed for a text-based match
 */
public record DetectorConfig(Duration burstWindow, int minBurst, Duration gap, Duration maxSpan,
                             double textThreshold) {

    public static final DetectorConfig DEFAULT = new DetectorConfig(
            Duration.ofMinutes(30), 5, Duration.ofMinutes(30), Duration.ofHours(4), 0.35);

    public DetectorConfig {
        if (minBurst < 2) throw new IllegalArgumentException("minBurst must be >= 2");
        if (!(textThreshold > 0 && textThreshold <= 1)) throw new IllegalArgumentException("textThreshold must be in (0,1]");
        java.util.Objects.requireNonNull(burstWindow, "burstWindow");
        java.util.Objects.requireNonNull(gap, "gap");
        java.util.Objects.requireNonNull(maxSpan, "maxSpan");
        if (burstWindow.isNegative() || gap.isNegative() || maxSpan.isNegative()) {
            throw new IllegalArgumentException("durations must be non-negative");
        }
    }
}
