package dev.casesignal.model;

import java.time.Instant;
import java.util.List;

/** A suggested (and possibly human-decided) link between a case and an incident. */
public final class CaseLink {
    public enum Status { SUGGESTED, CONFIRMED, REJECTED }

    public final String incidentId;
    public final String caseId;
    public final String customerId;
    public final double score;
    public final List<Reason> reasons;
    public Status status = Status.SUGGESTED;
    public String decidedBy;
    public Instant decidedAt;
    public String note;

    public CaseLink(String incidentId, String caseId, String customerId, double score, List<Reason> reasons) {
        this.incidentId = incidentId;
        this.caseId = caseId;
        this.customerId = customerId;
        this.score = score;
        this.reasons = List.copyOf(reasons);
    }
}
