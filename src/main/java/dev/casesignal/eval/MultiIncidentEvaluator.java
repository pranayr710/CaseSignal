package dev.casesignal.eval;

import dev.casesignal.detect.Detector;
import dev.casesignal.model.Proposal;
import dev.casesignal.model.SupportCase;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Streaming evaluation of a detector against several labelled incidents at once.
 *
 * <p><b>Labels.</b> A label starting with {@code incident:} names a real shared incident; anything
 * else (by convention {@code unrelated:<kind>}) is a case that belongs to no incident. Only this
 * class and the generator read labels; detectors receive bare cases.
 *
 * <p><b>Mapping.</b> Each proposal is assigned to the incident label held by a strict majority of
 * its suggested cases. A proposal with no such majority (unrelated majority or a tie) is a
 * <em>false incident</em>. Several proposals mapped to one incident count as duplicates.
 *
 * <p><b>Links.</b> A suggestion is correct when the case's label equals its proposal's mapped
 * incident; every other suggestion — including every suggestion of a false incident — is a false
 * link. Recall counts distinct incident cases linked correctly over all incident cases, so missed
 * incidents contribute their whole size to the denominator.
 *
 * <p><b>Streaming.</b> Cases are fed in arrival order. After each arrival the detector is re-run on
 * every case received so far (detectors are deterministic on a set), and an incident counts as
 * detected at the first arrival after which some proposal maps to it. Latency is measured from the
 * incident's earliest {@code createdAt} (onset) to that arrival time, so late-arriving reports
 * honestly delay detection. Final link metrics use the full set.
 *
 * <p>Every ratio whose denominator is zero is {@code null}, never 0 or NaN.
 */
public final class MultiIncidentEvaluator {
    public static final String INCIDENT_PREFIX = "incident:";

    private MultiIncidentEvaluator() {}

    public static boolean isIncident(String label) {
        return label != null && label.startsWith(INCIDENT_PREFIX);
    }

    /**
     * @param arrivalOrder cases in the order they reach the system
     * @param labels       caseId → label for every case
     * @param arrivals     caseId → arrival time for every case; must be non-decreasing along arrivalOrder
     */
    public static HoldoutReport.DetectorResult evaluate(Detector detector, List<SupportCase> arrivalOrder,
                                                        Map<String, String> labels, Map<String, Instant> arrivals) {
        Map<String, SupportCase> byId = new LinkedHashMap<>();
        Instant prev = null;
        for (SupportCase c : arrivalOrder) {
            if (byId.put(c.caseId(), c) != null) throw new IllegalArgumentException("duplicate case " + c.caseId());
            if (!labels.containsKey(c.caseId())) throw new IllegalArgumentException("no label for case " + c.caseId());
            Instant a = arrivals.get(c.caseId());
            if (a == null) throw new IllegalArgumentException("no arrival for case " + c.caseId());
            if (prev != null && a.isBefore(prev)) throw new IllegalArgumentException("arrivals out of order at " + c.caseId());
            prev = a;
        }

        // Ground truth per incident, in a stable (sorted) order.
        Map<String, List<SupportCase>> truth = new TreeMap<>();
        int unrelated = 0;
        for (SupportCase c : arrivalOrder) {
            String l = labels.get(c.caseId());
            if (isIncident(l)) truth.computeIfAbsent(l, k -> new ArrayList<>()).add(c);
            else unrelated++;
        }

        // Streaming pass: first arrival after which each incident is detected.
        Map<String, Integer> detectedAtIndex = new HashMap<>();
        List<SupportCase> prefix = new ArrayList<>();
        for (int i = 0; i < arrivalOrder.size(); i++) {
            prefix.add(arrivalOrder.get(i));
            if (detectedAtIndex.size() == truth.size()) break;
            for (Proposal p : detector.detect(prefix)) {
                String m = mappedLabel(p, labels);
                if (m != null) detectedAtIndex.putIfAbsent(m, i);
            }
        }

        // Final pass on the full set.
        List<Proposal> proposals = detector.detect(arrivalOrder);
        Map<String, Integer> proposalsPer = new HashMap<>();
        Map<String, Set<String>> correct = new HashMap<>();
        Map<String, Integer> suggestedPer = new HashMap<>();
        Set<String> unrelatedLinked = new HashSet<>();
        Map<String, Integer> unrelatedLinkedByKind = new TreeMap<>();
        Set<String> predictedPairs = new HashSet<>();
        int falseIncidents = 0, suggestions = 0, correctSuggestions = 0;
        for (Proposal p : proposals) {
            String m = mappedLabel(p, labels);
            if (m == null) falseIncidents++;
            else proposalsPer.merge(m, 1, Integer::sum);
            List<String> ids = new ArrayList<>();
            for (Proposal.Suggestion s : p.suggestions()) {
                String id = s.caseId();
                ids.add(id);
                suggestions++;
                String l = labels.get(id);
                if (l == null) throw new IllegalArgumentException("detector suggested unknown case " + id);
                if (m != null) suggestedPer.merge(m, 1, Integer::sum);
                if (m != null && m.equals(l)) {
                    correctSuggestions++;
                    correct.computeIfAbsent(m, k -> new HashSet<>()).add(id);
                }
                if (!isIncident(l) && unrelatedLinked.add(id)) unrelatedLinkedByKind.merge(l, 1, Integer::sum);
            }
            for (int a = 0; a < ids.size(); a++) {
                for (int b = a + 1; b < ids.size(); b++) predictedPairs.add(pair(ids.get(a), ids.get(b)));
            }
        }

        long truePairs = 0;
        for (List<SupportCase> cs : truth.values()) truePairs += (long) cs.size() * (cs.size() - 1) / 2;
        long pairHits = 0;
        for (String pr : predictedPairs) {
            int bar = pr.indexOf('\n');
            String la = labels.get(pr.substring(0, bar));
            if (isIncident(la) && la.equals(labels.get(pr.substring(bar + 1)))) pairHits++;
        }

        List<HoldoutReport.IncidentResult> perIncident = new ArrayList<>();
        int incidentCases = 0, linkedIncidentCases = 0, detected = 0, duplicates = 0;
        List<String> missed = new ArrayList<>();
        for (Map.Entry<String, List<SupportCase>> e : truth.entrySet()) {
            String l = e.getKey();
            List<SupportCase> cs = e.getValue();
            Instant onset = cs.stream().map(SupportCase::createdAt).min(Instant::compareTo).orElseThrow();
            Instant firstArrival = arrivals.get(cs.get(0).caseId());
            Integer idx = detectedAtIndex.get(l);
            Instant detectedAt = idx == null ? null : arrivals.get(arrivalOrder.get(idx).caseId());
            Integer arrivedBefore = null;
            if (idx != null) {
                int n = 0;
                for (int i = 0; i <= idx; i++) if (l.equals(labels.get(arrivalOrder.get(i).caseId()))) n++;
                arrivedBefore = n;
            }
            int linked = correct.getOrDefault(l, Set.of()).size();
            int sugg = suggestedPer.getOrDefault(l, 0);
            int nProps = proposalsPer.getOrDefault(l, 0);
            incidentCases += cs.size();
            linkedIncidentCases += linked;
            if (idx != null) detected++;
            else missed.add(l);
            duplicates += Math.max(0, nProps - 1);
            perIncident.add(new HoldoutReport.IncidentResult(l, cs.size(), idx != null, onset.toString(),
                    detectedAt == null ? null : detectedAt.toString(), minutes(onset, detectedAt),
                    minutes(firstArrival, detectedAt), arrivedBefore, nProps, Math.max(0, nProps - 1), linked,
                    sugg, ratio(linked, cs.size()), ratio(countCorrectSuggestions(proposals, labels, l), sugg)));
        }

        int falseLinks = suggestions - correctSuggestions;
        return new HoldoutReport.DetectorResult(detector.name(), truth.size(), detected, missed,
                proposals.size(), falseIncidents, duplicates, incidentCases, linkedIncidentCases, suggestions,
                correctSuggestions, falseLinks, ratio(linkedIncidentCases, incidentCases),
                ratio(correctSuggestions, suggestions), ratio(falseLinks, suggestions), unrelated,
                unrelatedLinked.size(), ratio(unrelatedLinked.size(), unrelated), unrelatedLinkedByKind,
                predictedPairs.size(), truePairs, pairHits, ratio(pairHits, predictedPairs.size()),
                ratio(pairHits, truePairs), perIncident);
    }

    private static int countCorrectSuggestions(List<Proposal> proposals, Map<String, String> labels, String l) {
        int n = 0;
        for (Proposal p : proposals) {
            if (!l.equals(mappedLabel(p, labels))) continue;
            for (Proposal.Suggestion s : p.suggestions()) if (l.equals(labels.get(s.caseId()))) n++;
        }
        return n;
    }

    /** Incident label held by a strict majority of the proposal's suggestions, else null. */
    static String mappedLabel(Proposal p, Map<String, String> labels) {
        Map<String, Integer> counts = new HashMap<>();
        for (Proposal.Suggestion s : p.suggestions()) counts.merge(labels.get(s.caseId()), 1, Integer::sum);
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (isIncident(e.getKey()) && e.getValue() * 2 > p.suggestions().size()) return e.getKey();
        }
        return null;
    }

    private static String pair(String a, String b) {
        return a.compareTo(b) < 0 ? a + "\n" + b : b + "\n" + a;
    }

    private static Double minutes(Instant from, Instant to) {
        if (from == null || to == null) return null;
        return Math.round(Duration.between(from, to).toSeconds() / 6.0) / 10.0;
    }

    static Double ratio(long num, long den) {
        if (den == 0) return null;
        return Math.round(1000.0 * num / den) / 1000.0;
    }
}
