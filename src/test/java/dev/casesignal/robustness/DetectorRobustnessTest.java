package dev.casesignal.robustness;

import dev.casesignal.detect.*;
import dev.casesignal.model.*;
import org.junit.jupiter.api.Test;

import java.time.*;
import java.util.*;
import java.util.stream.*;

import static org.junit.jupiter.api.Assertions.*;

class DetectorRobustnessTest {
    private static final Instant START = Instant.parse("2026-01-01T10:00:00Z");
    private static final DetectorConfig CFG = new DetectorConfig(
            Duration.ofMinutes(10), 3, Duration.ofMinutes(10), Duration.ofMinutes(30), .35);

    private SupportCase support(String id, String product, String error, String provider, long minute, String text) {
        return new SupportCase(id, "customer-" + id, product, error, provider,
                text, "", START.plusSeconds(minute * 60), "test");
    }

    private List<SupportCase> burst(String prefix, String product, String error, String provider, long start) {
        return IntStream.range(0, 3).mapToObj(i -> support(prefix + i, product, error,
                provider, start + i, "Checkout gateway unavailable payment failed")).toList();
    }

    private Set<String> ids(List<Proposal> proposals) {
        return proposals.stream().flatMap(p -> p.suggestions().stream())
                .map(Proposal.Suggestion::caseId).collect(Collectors.toSet());
    }

    @Test void sameErrorAcrossProvidersProducesSeparateIncidents() {
        List<SupportCase> cases = new ArrayList<>(burst("a", "Checkout", "503", "One", 0));
        cases.addAll(burst("b", "Checkout", "503", "Two", 0));
        List<Proposal> found = new BaselineDetector(CFG).detect(cases);
        assertEquals(2, found.size());
        for (Proposal incident : found) {
            assertEquals(3, incident.suggestions().size());
            assertTrue(incident.suggestions().stream().allMatch(s -> s.caseId().startsWith(
                    "One".equals(incident.provider()) ? "a" : "b")));
        }
    }

    @Test void structuredSignatureDoesNotAliasDelimiterContainingFields() {
        List<SupportCase> cases = new ArrayList<>(burst("a", "Checkout|X", "E", "P", 0));
        cases.addAll(burst("b", "Checkout", "X|E", "P", 0));
        assertEquals(2, new BaselineDetector(CFG).detect(cases).size(),
                "Valid field values must not collide when composing the grouping key");
    }

    @Test void aSteadyTrickleCannotCreateAnUnboundedIncident() {
        List<SupportCase> cases = new ArrayList<>(burst("seed", "Checkout", "503", "One", 0));
        for (int minute = 10; minute <= 100; minute += 8) {
            cases.add(support("later" + minute, "Checkout", "503", "One", minute, "Gateway failed"));
        }
        List<Proposal> found = new BaselineDetector(CFG).detect(cases);
        assertFalse(found.isEmpty());
        for (Proposal proposal : found) assertTrue(Duration.between(proposal.firstSeen(),
                proposal.lastSeen()).compareTo(CFG.maxSpan()) <= 0);
    }

    @Test void hybridDoesNotAbsorbExplicitDeclinesOrOtherProducts() {
        List<SupportCase> cases = new ArrayList<>(burst("real", "Checkout", "503", "One", 0));
        cases.add(support("decline", "Checkout", "CARD-DECLINED", "One", 3,
                "Checkout gateway unavailable payment failed"));
        cases.add(support("otherProduct", "Subscriptions", null, "One", 3,
                "Checkout gateway unavailable payment failed"));
        cases.add(support("otherProvider", "Checkout", null, "Two", 3,
                "Checkout gateway unavailable payment failed"));
        Set<String> suggestions = ids(new HybridDetector(CFG).detect(cases));
        assertFalse(suggestions.contains("decline"));
        assertFalse(suggestions.contains("otherProduct"));
        assertFalse(suggestions.contains("otherProvider"));
    }

    @Test void shuffledArrivalCollectionProducesDeterministicDetection() {
        List<SupportCase> cases = new ArrayList<>(burst("real", "Checkout", "503", "One", 0));
        cases.add(support("missing", "Checkout", null, "One", 3,
                "Checkout gateway unavailable payment failed"));
        for (Detector detector : List.of(new BaselineDetector(CFG), new TextSimilarityDetector(CFG),
                new HybridDetector(CFG))) {
            List<Proposal> expected = detector.detect(cases);
            for (int seed = 0; seed < 20; seed++) {
                Collections.shuffle(cases, new Random(seed));
                assertEquals(expected, detector.detect(cases), detector.name() + " seed " + seed);
            }
        }
    }

    @Test void insufficientEvidenceNeverOpensIncident() {
        List<SupportCase> cases = burst("one", "Checkout", "503", "One", 0).subList(0, 2);
        for (Detector detector : List.of(new BaselineDetector(CFG), new TextSimilarityDetector(CFG),
                new HybridDetector(CFG))) assertTrue(detector.detect(cases).isEmpty(), detector.name());
    }

    @Test void nonFiniteThresholdIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new DetectorConfig(
                Duration.ofMinutes(10), 3, Duration.ofMinutes(10), Duration.ofHours(1), Double.NaN));
    }

    @Test void evidenceScoresAreFiniteAndBounded() {
        List<SupportCase> cases = burst("real", "Checkout", "503", "One", 0);
        for (Detector detector : List.of(new BaselineDetector(CFG), new TextSimilarityDetector(CFG),
                new HybridDetector(CFG))) {
            for (Proposal proposal : detector.detect(cases)) {
                assertEquals(START.plusSeconds(120), proposal.detectedAt());
                for (Proposal.Suggestion suggestion : proposal.suggestions()) {
                    assertTrue(Double.isFinite(suggestion.score()));
                    assertTrue(suggestion.score() >= 0 && suggestion.score() <= 1);
                    assertFalse(suggestion.reasons().isEmpty());
                }
            }
        }
    }
}
