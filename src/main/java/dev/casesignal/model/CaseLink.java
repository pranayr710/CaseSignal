package dev.casesignal.model;

import java.time.Instant;
import java.util.List;

/**
 * A suggested (and possibly human-decided) link between a case and an incident.
 * WITHDRAWN: the suggestion was retracted (never decided) because a case revision means the
 * detector no longer proposes it; the case is then free to be suggested elsewhere.
 */
public final class CaseLink {
    public enum Status { SUGGESTED, CONFIRMED, REJECTED, WITHDRAWN }

    public final String incidentId;
    public final String caseId;
    public final String customerId;
    public final double score;
    public final List<Reason> reasons;
    public Status status = Status.SUGGESTED;
    public String decidedBy;
    public Instant decidedAt;
    public String note;
    /** Set when the case changed after a human decision; the decision stands until someone reviews it. */
    public boolean needsReview;
    public String reviewReason;
    /** True when a person removed the link (WITHDRAWN); it is never suggested to this incident again. */
    public boolean unlinked;
    /** Incident this link was moved from by a merge (decision and reasons preserved), else null. */
    public String mergedFrom;

    public CaseLink(String incidentId, String caseId, String customerId, double score, List<Reason> reasons) {
        this.incidentId = incidentId;
        this.caseId = caseId;
        this.customerId = customerId;
        this.score = score;
        this.reasons = List.copyOf(reasons);
    }
}
