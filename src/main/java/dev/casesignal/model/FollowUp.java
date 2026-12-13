package dev.casesignal.model;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

/** One customer who must hear back once an incident is resolved. One per (incident, customer). */
public final class FollowUp {
    public enum Status { OPEN, DONE }

    public final String followUpId;
    public final String incidentId;
    public final String customerId;
    public final Set<String> caseIds = new LinkedHashSet<>();
    public final Instant createdAt;
    public Status status = Status.OPEN;
    public String completedBy;
    public Instant completedAt;

    public FollowUp(String incidentId, String customerId, Instant createdAt) {
        this.followUpId = id(incidentId, customerId);
        this.incidentId = incidentId;
        this.customerId = customerId;
        this.createdAt = createdAt;
    }

    public static String id(String incidentId, String customerId) {
        return "FU-" + incidentId + "-" + customerId;
    }
}
