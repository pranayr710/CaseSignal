package dev.casesignal.eval;

import dev.casesignal.detect.Detector;
import dev.casesignal.model.Proposal;
import dev.casesignal.model.SupportCase;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.casesignal.TestCases.T0;
import static dev.casesignal.TestCases.c;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Metric arithmetic checked against a scripted detector, so every number is computed by hand. */
class MultiIncidentEvaluatorTest {

    /** Emits a fixed grouping, but only once all of a group's cases have arrived. */
    private record Scripted(List<List<String>> groups) implements Detector {
        public String name() {
            return "scripted";
        }

        public List<Proposal> detect(Collection<SupportCase> cases) {
            Set<String> present = new java.util.HashSet<>();
            cases.forEach(x -> present.add(x.caseId()));
            List<Proposal> out = new ArrayList<>();
            for (List<String> g : groups) {
                if (!present.containsAll(g)) continue;
                List<Proposal.Suggestion> s = g.stream().map(id -> new Proposal.Suggestion(id, 1.0, List.of())).toList();
                out.add(new Proposal("scripted", String.join("+", g), "t", "P", null, null, g.get(0), T0, T0, T0, s));
            }
            return out;
        }
    }

    private final List<SupportCase> cases = new ArrayList<>();
    private final Map<String, String> labels = new LinkedHashMap<>();
    private final Map<String, Instant> arrivals = new LinkedHashMap<>();

    private void add(String id, int createdMinute, int arrivalMinute, String label) {
        cases.add(c(id, "u-" + id, createdMinute, "P", null, "text " + id));
        labels.put(id, label);
        arrivals.put(id, T0.plusSeconds(arrivalMinute * 60L));
    }

    private void standardData() {
        add("a1", 0, 0, "incident:A");
        add("a2", 1, 1, "incident:A");
        add("x1", 2, 2, "unrelated:noise");
        add("a3", 3, 3, "incident:A");
        add("b1", 4, 4, "incident:B");
        add("b2", 5, 5, "incident:B");
        add("a4", 1, 20, "incident:A"); // late arrival: created minute 1, arrives minute 20
        add("x2", 6, 21, "unrelated:noise");
        add("c1", 7, 22, "incident:C"); // never proposed → missed
        add("c2", 8, 23, "incident:C");
    }

    @Test
    void reportsRecallPrecisionFalseLinksDuplicatesPairsAndMisses() {
        standardData();
        // A found twice (one proposal includes an unrelated case), B mixed with noise in a tie → false incident.
        Scripted d = new Scripted(List.of(List.of("a1", "a2", "a3"), List.of("a4", "a1", "x1"),
                List.of("b1", "x2")));
        HoldoutReport.DetectorResult r = MultiIncidentEvaluator.evaluate(d, cases, labels, arrivals);

        assertEquals(3, r.incidents());
        assertEquals(1, r.incidentsDetected());
        assertEquals(List.of("incident:B", "incident:C"), r.missedIncidents());
        assertEquals(3, r.proposals());
        assertEquals(1, r.falseIncidents());
        assertEquals(1, r.duplicateIncidents());
        assertEquals(8, r.incidentCases());
        assertEquals(4, r.linkedIncidentCases()); // a1..a4, a1 counted once
        assertEquals(8, r.suggestions());
        assertEquals(5, r.correctSuggestions()); // a1,a2,a3,a4,a1
        assertEquals(3, r.falseLinks()); // x1, plus b1 and x2 inside the false incident
        assertEquals(0.5, r.recall());
        assertEquals(0.625, r.precision());
        assertEquals(0.375, r.falseLinkRate());
        assertEquals(2, r.unrelatedCases());
        assertEquals(2, r.unrelatedCasesLinked());
        assertEquals(1.0, r.unrelatedLinkRate());
        assertEquals(Map.of("unrelated:noise", 2), r.unrelatedLinkedByKind());
        // predicted pairs: {a1a2,a1a3,a2a3} ∪ {a1a4,a1x1,a4x1} ∪ {b1x2} = 7; true: C(4,2)+1+1 = 8; hits: 4
        assertEquals(7, r.predictedPairs());
        assertEquals(8, r.truePairs());
        assertEquals(4, r.correctPairs());
        assertEquals(0.571, r.pairwisePrecision());
        assertEquals(0.5, r.pairwiseRecall());

        HoldoutReport.IncidentResult a = r.perIncident().get(0);
        assertEquals("incident:A", a.label());
        assertTrue(a.detected());
        assertEquals(3.0, a.latencyFromOnsetMinutes()); // a3 arrives at minute 3
        assertEquals(3, a.casesArrivedAtDetection());
        assertEquals(2, a.proposals());
        assertEquals(1, a.duplicates());
        assertEquals(1.0, a.recall());
        assertEquals(0.833, a.precision()); // 5 of 6 suggestions

        HoldoutReport.IncidentResult c = r.perIncident().get(2);
        assertFalse(c.detected());
        assertNull(c.detectedAt());
        assertNull(c.latencyFromOnsetMinutes());
        assertNull(c.casesArrivedAtDetection());
        assertEquals(0.0, c.recall());
        assertNull(c.precision()); // nothing suggested for C: zero denominator, not 0
    }

    @Test
    void lateArrivalsDelayDetection() {
        standardData();
        HoldoutReport.DetectorResult r = MultiIncidentEvaluator.evaluate(
                new Scripted(List.of(List.of("a1", "a4"))), cases, labels, arrivals);
        HoldoutReport.IncidentResult a = r.perIncident().get(0);
        assertEquals(20.0, a.latencyFromOnsetMinutes());
        assertEquals(20.0, a.latencyFromFirstArrivalMinutes());
        assertEquals(4, a.casesArrivedAtDetection()); // a1,a2,a3 and a4
    }

    @Test
    void zeroDenominatorsAreNull() {
        add("x1", 0, 0, "unrelated:noise");
        HoldoutReport.DetectorResult r = MultiIncidentEvaluator.evaluate(new Scripted(List.of()), cases, labels, arrivals);
        assertEquals(0, r.incidents());
        assertNull(r.recall());
        assertNull(r.precision());
        assertNull(r.falseLinkRate());
        assertNull(r.pairwisePrecision());
        assertNull(r.pairwiseRecall());
        assertEquals(0.0, r.unrelatedLinkRate());

        HoldoutReport.DetectorResult none = MultiIncidentEvaluator.evaluate(new Scripted(List.of()), List.of(),
                Map.of(), Map.of());
        assertNull(none.unrelatedLinkRate());
    }

    @Test
    void tieIsAFalseIncident() {
        add("a1", 0, 0, "incident:A");
        add("a2", 1, 1, "incident:A");
        add("b1", 2, 2, "incident:B");
        add("b2", 3, 3, "incident:B");
        HoldoutReport.DetectorResult r = MultiIncidentEvaluator.evaluate(
                new Scripted(List.of(List.of("a1", "a2", "b1", "b2"))), cases, labels, arrivals);
        assertEquals(1, r.falseIncidents());
        assertEquals(0, r.incidentsDetected());
        assertEquals(4, r.falseLinks());
        assertEquals(0.0, r.recall());
        assertEquals(1.0 / 3, r.pairwisePrecision(), 0.001);
    }

    @Test
    void rejectsMissingLabelsArrivalsAndDisorder() {
        add("a1", 0, 5, "incident:A");
        add("a2", 1, 4, "incident:A");
        Scripted d = new Scripted(List.of());
        assertThrows(IllegalArgumentException.class, () -> MultiIncidentEvaluator.evaluate(d, cases, labels, arrivals));
        assertThrows(IllegalArgumentException.class,
                () -> MultiIncidentEvaluator.evaluate(d, cases.subList(0, 1), Map.of(), arrivals));
        assertThrows(IllegalArgumentException.class,
                () -> MultiIncidentEvaluator.evaluate(d, cases.subList(0, 1), labels, Map.of()));
    }
}
