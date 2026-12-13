package dev.casesignal.detect;

import dev.casesignal.model.Proposal;
import dev.casesignal.model.SupportCase;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * Groups cases into likely shared incidents. Implementations process cases strictly in
 * {@link #ORDER} and only look backwards in time, so they behave as they would online and
 * give the same output for the same set of cases regardless of arrival order.
 */
public interface Detector {
    Comparator<SupportCase> ORDER = Comparator.comparing(SupportCase::createdAt).thenComparing(SupportCase::caseId);

    String name();

    List<Proposal> detect(Collection<SupportCase> cases);

    static List<SupportCase> sorted(Collection<SupportCase> cases) {
        return cases.stream().sorted(ORDER).toList();
    }

    static Detector byName(String name, DetectorConfig config) {
        return switch (name) {
            case BaselineDetector.NAME -> new BaselineDetector(config);
            case TextSimilarityDetector.NAME -> new TextSimilarityDetector(config);
            case HybridDetector.NAME -> new HybridDetector(config);
            default -> throw new IllegalArgumentException("unknown detector: " + name);
        };
    }

    List<String> NAMES = List.of(BaselineDetector.NAME, TextSimilarityDetector.NAME, HybridDetector.NAME);
}
