package dev.casesignal.model;

import java.time.Instant;
import java.util.List;

/**
 * A detector's output: a likely shared incident and the cases it suggests linking.
 *
 * @param detectedAt createdAt of the case whose arrival made the detector open the incident
 */
public record Proposal(
        String detector,
        String signature,
        String title,
        String product,
        String errorCode,
        String provider,
        String firstCaseId,
        Instant firstSeen,
        Instant lastSeen,
        Instant detectedAt,
        List<Suggestion> suggestions) {

    public record Suggestion(String caseId, double score, List<Reason> reasons) {}
}
