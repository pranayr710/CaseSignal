package dev.casesignal.eval;

import dev.casesignal.detect.Detector;
import dev.casesignal.model.Proposal;
import dev.casesignal.model.SupportCase;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Scores a detector against labelled cases. The only class that reads labels.
 * Ratios with a zero denominator are null, never 0 or NaN.
 */
public final class Evaluator {
    private Evaluator() {}

    public record Metrics(String detector, boolean detected, Double detectionLatencyMinutes,
                          Integer casesBeforeDetection, Double recall, Double precision, Double falseLinkRate,
                          int falseIncidents, int incidents, int suggested, int truePositives, int falsePositives,
                          int labelledPositives) {
        public Map<String, Object> toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("detector", detector);
            m.put("detected", detected);
            m.put("detectionLatencyMinutes", detectionLatencyMinutes);
            m.put("casesBeforeDetection", casesBeforeDetection);
            m.put("recall", recall);
            m.put("precision", precision);
            m.put("falseLinkRate", falseLinkRate);
            m.put("falseIncidents", falseIncidents);
            m.put("incidents", incidents);
            m.put("suggested", suggested);
            m.put("truePositives", truePositives);
            m.put("falsePositives", falsePositives);
            m.put("labelledPositives", labelledPositives);
            return m;
        }
    }

    /**
     * @param positiveLabel label of the incident being looked for
     */
    public static Metrics evaluate(Detector detector, Collection<SupportCase> cases, Map<String, String> labels,
                                   String positiveLabel) {
        for (SupportCase c : cases) {
            if (!labels.containsKey(c.caseId())) throw new IllegalArgumentException("no label for case " + c.caseId());
        }
        List<Proposal> proposals = detector.detect(cases);
        Map<String, Instant> created = new HashMap<>();
        cases.forEach(c -> created.put(c.caseId(), c.createdAt()));

        int positives = 0;
        Instant firstPositive = null;
        for (SupportCase c : cases) {
            if (!positiveLabel.equals(labels.get(c.caseId()))) continue;
            positives++;
            if (firstPositive == null || c.createdAt().isBefore(firstPositive)) firstPositive = c.createdAt();
        }

        int falseIncidents = 0, suggested = 0, tp = 0, fp = 0;
        Instant detectedAt = null;
        for (Proposal p : proposals) {
            int pos = 0;
            for (Proposal.Suggestion s : p.suggestions()) {
                if (positiveLabel.equals(labels.get(s.caseId()))) pos++;
            }
            // Majority label decides which incident this proposal is; ties count as not the outage.
            if (pos * 2 <= p.suggestions().size()) {
                falseIncidents++;
                continue;
            }
            suggested += p.suggestions().size();
            tp += pos;
            fp += p.suggestions().size() - pos;
            if (detectedAt == null || p.detectedAt().isBefore(detectedAt)) detectedAt = p.detectedAt();
        }

        Double latency = null;
        Integer before = null;
        if (detectedAt != null && firstPositive != null) {
            latency = Duration.between(firstPositive, detectedAt).toSeconds() / 60.0;
            latency = Math.round(latency * 10) / 10.0;
            int n = 0;
            for (SupportCase c : cases) {
                if (positiveLabel.equals(labels.get(c.caseId())) && !c.createdAt().isAfter(detectedAt)) n++;
            }
            before = n;
        }
        return new Metrics(detector.name(), detectedAt != null, latency, before, ratio(tp, positives),
                ratio(tp, suggested), ratio(fp, suggested), falseIncidents, proposals.size(), suggested, tp, fp,
                positives);
    }

    static Double ratio(int num, int den) {
        if (den == 0) return null;
        return Math.round(1000.0 * num / den) / 1000.0;
    }
}
